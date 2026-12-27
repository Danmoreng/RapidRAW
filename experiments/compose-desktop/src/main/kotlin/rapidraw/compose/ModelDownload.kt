package rapidraw.compose

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal data class ModelDownloadProgress(val downloaded: Long, val total: Long)

private data class ModelFile(val relative: String, val bytes: Long, val checksum: String, val source: String)

internal suspend fun downloadEmbeddingModel(
    precision: EmbeddingPrecision, progress: (ModelDownloadProgress) -> Unit,
): Path = when (precision) {
    EmbeddingPrecision.Fp32 -> downloadPinnedModel("embeddinggemma2", nativeImages.semantic_model_manifest(),
        nativeImages::semantic_verify_assets, progress)
    EmbeddingPrecision.Fp16 -> downloadPinnedModel("embeddinggemma2-fp16", nativeImages.semantic_model_fp16_manifest(),
        nativeImages::semantic_verify_fp16_assets, progress)
}

internal suspend fun downloadPinnedModel(
    name: String, pinnedManifest: String, verify: (String) -> Int, progress: (ModelDownloadProgress) -> Unit,
    reuseFrom: Path? = null,
): Path {
    val manifest = Json.parseToJsonElement(pinnedManifest).jsonObject
    val repository = manifest.getValue("repository").jsonPrimitive.content
    val revision = manifest.getValue("revision").jsonPrimitive.content
    val files = manifest.getValue("files").jsonArray.map { entry ->
        val file = entry.jsonObject
        val path = file.getValue("path").jsonPrimitive.content
        ModelFile(path, file.getValue("bytes").jsonPrimitive.long, file.getValue("sha256").jsonPrimitive.content,
            file["source"]?.jsonPrimitive?.content ?: "$repository/resolve/$revision/$path")
    }
    val root = Files.createDirectories(composeConfigDirectory.resolve("models"))
    val version = "$name-${revision.take(12)}"
    val final = root.resolve(version)
    FileChannel.open(root.resolve("$version.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
        val lock = channel.tryLock() ?: error("Another RapidRAW window is downloading the model.")
        lock.use {
            if (Files.isDirectory(final) && verify(final.toString()) == 0) return final
            val staging = Files.createDirectories(root.resolve("$version.partial"))
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL).build()
            val total = files.sumOf { it.bytes }
            var completed = 0L
            for (file in files) {
                currentCoroutineContext().ensureActive()
                val destination = staging.resolve(file.relative).normalize()
                check(destination.startsWith(staging) && destination != staging) { "Invalid model asset path." }
                Files.createDirectories(destination.parent)
                if (!validAsset(destination, file)) {
                    val partial = destination.resolveSibling(destination.fileName.toString() + ".part")
                    val shared = reuseFrom?.resolve(file.relative)
                    if (shared != null && validAsset(shared, file)) {
                        Files.copy(shared, partial, StandardCopyOption.REPLACE_EXISTING)
                    } else {
                        val url = URI.create("https://huggingface.co/${file.source}?download=true")
                        fetchModelAsset(client, url, partial, file) { progress(ModelDownloadProgress(completed + it, total)) }
                    }
                    if (!validAsset(partial, file)) {
                        Files.deleteIfExists(partial)
                        error("Checksum failed for ${file.relative}. Resume the download to retry that file.")
                    }
                    Files.move(partial, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
                completed += file.bytes
                progress(ModelDownloadProgress(completed, total))
            }
            currentCoroutineContext().ensureActive()
            checkNative(verify(staging.toString()), "Could not verify the complete model.")
            val destination = if (Files.exists(final)) root.resolve("$version-${UUID.randomUUID().toString().take(8)}") else final
            return Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}

private suspend fun fetchModelAsset(
    client: HttpClient, uri: URI, partial: Path, file: ModelFile, progress: (Long) -> Unit,
) {
    var offset = if (Files.isRegularFile(partial)) Files.size(partial) else 0L
    if (offset == file.bytes) return
    if (offset > file.bytes) {
        Files.delete(partial)
        offset = 0L
    }
    val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(15)).GET()
    if (offset > 0) request.header("Range", "bytes=$offset-")
    val response = runInterruptible { client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream()) }
    response.body().use { body ->
        currentCoroutineContext().ensureActive()
        val resume = response.statusCode() == 206
        if (resume) {
            val range = response.headers().firstValue("Content-Range").orElse("")
            check(range == "bytes $offset-${file.bytes - 1}/${file.bytes}") { "Unexpected byte range for ${file.relative}." }
        } else {
            check(response.statusCode() == 200) { "Download failed for ${file.relative} (HTTP ${response.statusCode()})." }
            offset = 0L
        }
        val mode = if (resume) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING
        Files.newOutputStream(partial, StandardOpenOption.CREATE, StandardOpenOption.WRITE, mode).use { output ->
            val buffer = ByteArray(128 * 1024)
            var last = offset
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = runInterruptible { body.read(buffer) }
                if (count < 0) break
                offset += count
                check(offset <= file.bytes) { "The server returned too much data for ${file.relative}." }
                output.write(buffer, 0, count)
                if (offset - last >= 4 * 1024 * 1024) {
                    progress(offset)
                    last = offset
                }
            }
        }
        check(offset == file.bytes) { "The download for ${file.relative} ended early. Resume to continue." }
    }
}

private fun validAsset(path: Path, file: ModelFile): Boolean {
    if (!Files.isRegularFile(path) || Files.size(path) != file.bytes) return false
    val hash = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return java.util.HexFormat.of().formatHex(hash.digest()) == file.checksum
}

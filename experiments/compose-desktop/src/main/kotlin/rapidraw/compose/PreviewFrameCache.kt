package rapidraw.compose

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class Bm3dCacheKey(val source: ImageSourceStamp, val settings: Bm3dSettings, val mode: ProcessingMode, val lensCa: Boolean)

// Match the sensor development version across preview, denoise and edited thumbnails.
internal const val RAW_DEVELOPMENT_CACHE_SUFFIX = "\nraw-development-v2"

private data class RawCacheKey(val stamp: ImageSourceStamp, val lensCa: Boolean)

internal class PreviewFrameCache : AutoCloseable {
    private val directory = composeCacheDirectory.resolve("preview-frames-v1")
    private val trace = System.getenv("RAPIDRAW_COMPOSE_TRACE") != null
    private val rawMemory = FrameMemory<RawCacheKey, DevelopedRaw>(
        512 * mib, DevelopedRaw::bytes, DevelopedRaw::retain, DevelopedRaw::dispose,
    )
    private val bm3dMemory = FrameMemory<Bm3dCacheKey, DenoisedPreview>(
        768 * mib, DenoisedPreview::bytes, DenoisedPreview::retain, DenoisedPreview::release,
    )
    // Normal shutdown drains the bounded queue, including the last frame committed to the workspace.
    private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(2)) { job ->
        Thread(job, "RapidRAW preview cache writer").apply {
            isDaemon = false
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    fun develop(stamp: ImageSourceStamp, request: RawRequest, generation: Long, lensCa: Boolean): DevelopedRaw {
        val key = RawCacheKey(stamp, lensCa)
        rawMemory.acquire(key)?.let {
            if (trace) System.err.println("RAW preview memory cache hit")
            return it
        }
        val file = rawPath(stamp, lensCa)
        val cached = read(file) { path ->
            nativeImages.raw_read_cached(path, stamp.source.toString())?.let { frame -> DevelopedRaw(frame, stamp, lensCa) }
        }
        if (cached != null) {
            rawMemory.remember(key, cached)
            if (trace) System.err.println("RAW preview disk cache hit")
            return cached
        }
        val decoded = request.load(stamp, generation, lensCa)
        if (stillCurrent(stamp)) {
            rawMemory.remember(key, decoded)
            if (decoded.retain()) write("raw", stamp, decoded::dispose) {
                decoded.withFrame { frame -> nativeImages.raw_write_cached(file.toString(), frame) } == 0
            }
        }
        return decoded
    }

    fun rawDimensions(stamp: ImageSourceStamp): PixelSize? {
        val file = sequenceOf(rawPath(stamp, false), rawPath(stamp, true))
            .firstOrNull { Files.isRegularFile(it) } ?: return null
        val size = IntArray(2)
        return if (nativeImages.raw_cached_dimensions(file.toString(), size) == 0) PixelSize(size[0], size[1]) else null
    }

    // BM3D memory entries are inserted, used and released on the editor event thread.
    fun bm3d(key: Bm3dCacheKey): DenoisedPreview? = bm3dMemory[key]

    fun readBm3d(key: Bm3dCacheKey): DenoisedPreview? {
        val result = read(bm3dPath(key)) { path ->
            val fallback = IntArray(1)
            nativeImages.bm3d_read_cached(path, fallback)?.let { DenoisedPreview(it, fallback[0] != 0) }
        }
        if (result != null && trace) System.err.println("${key.settings.method.label} ${key.settings.strength}% disk cache hit")
        return result
    }

    fun rememberBm3d(key: Bm3dCacheKey, result: DenoisedPreview, persist: Boolean) {
        bm3dMemory.remember(key, result)
        if (!persist || !result.retain()) return
        val file = bm3dPath(key)
        write("bm3d", key.source, result::release) {
            result.withFrame { nativeImages.bm3d_write_cached(file.toString(), it, if (result.cpuFallback) 1 else 0) } == 0
        }
    }

    private fun rawPath(stamp: ImageSourceStamp, lensCa: Boolean): Path =
        cachePath("raw", stamp.toString() + RAW_DEVELOPMENT_CACHE_SUFFIX + if (lensCa) LENSFUN_RAW_CACHE_SUFFIX else "")

    private fun bm3dPath(key: Bm3dCacheKey): Path {
        val method = if (key.settings.method == DenoiseMethod.Nind) "\nNIND-v7" else ""
        val lensCa = if (key.lensCa) LENSFUN_RAW_CACHE_SUFFIX else ""
        val rawVersion = if (photoFormat(key.source.source) == PhotoFormat.Raw) RAW_DEVELOPMENT_CACHE_SUFFIX else ""
        return cachePath("bm3d", "${key.source}\n${key.settings.strength.toRawBits()}\n${key.mode.name}$method$lensCa$rawVersion")
    }

    private fun cachePath(kind: String, identity: String): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return directory.resolve("$kind-${HexFormat.of().formatHex(hash)}.f16")
    }

    private fun <T : Any> read(file: Path, load: (String) -> T?): T? {
        if (!Files.isRegularFile(file)) return null
        val result = load(file.toString())
        if (result == null) {
            if (trace) System.err.println("Preview cache miss: ${nativeImages.image_error()}")
        } else {
            runCatching { Files.setLastModifiedTime(file, FileTime.from(Instant.now())) }
        }
        return result
    }

    private fun write(kind: String, stamp: ImageSourceStamp, release: () -> Unit, save: () -> Boolean) {
        val task = CacheWrite(kind, release) saveCurrent@{
            if (!stillCurrent(stamp)) return@saveCurrent
            if (save()) {
                prune(kind)
                if (trace) System.err.println("$kind preview disk cache stored")
            } else if (trace) {
                System.err.println("Could not store preview cache entry: ${nativeImages.image_error()}")
            }
        }
        try {
            writer.execute(task)
        } catch (_: RejectedExecutionException) {
            val first = writer.queue.filterIsInstance<CacheWrite>().let { pending ->
                pending.firstOrNull { it.kind == "raw" } ?: pending.firstOrNull().takeIf { kind == "bm3d" }
            }
            if (first != null && writer.queue.remove(first)) first.release()
            try {
                writer.execute(task)
            } catch (_: RejectedExecutionException) {
                task.release()
            }
        }
    }

    private fun prune(kind: String) {
        val expired = FileTime.from(Instant.now().minus(1, ChronoUnit.DAYS))
        val entries = Files.list(directory).use { paths ->
            paths.map { path ->
                val name = path.fileName.toString()
                if (name.startsWith("$kind-") && name.endsWith(".f16")) {
                    runCatching { Triple(path, Files.getLastModifiedTime(path), Files.size(path)) }.getOrNull()
                } else {
                    if (name.startsWith("preview-") && name.endsWith(".partial")) runCatching {
                        if (Files.getLastModifiedTime(path) < expired) Files.deleteIfExists(path)
                    }
                    null
                }
            }.toList().filterNotNull().sortedByDescending { it.second }
        }
        var bytes = 0L
        for ((path, _, size) in entries) {
            bytes += size
            if (bytes > 1024 * mib) runCatching { Files.deleteIfExists(path) }
        }
    }

    override fun close() {
        rawMemory.close()
        bm3dMemory.close()
        writer.shutdown()
    }

    private class CacheWrite(val kind: String, val release: () -> Unit, val save: () -> Unit) : Runnable {
        override fun run() {
            try {
                runCatching(save).onFailure { System.err.println("Could not write preview cache: ${it.message}") }
            } finally {
                release()
            }
        }
    }

    companion object {
        private const val mib = 1024L * 1024
        fun stillCurrent(stamp: ImageSourceStamp): Boolean =
            runCatching { ImageSourceStamp.read(stamp.source) == stamp }.getOrDefault(false)
    }
}

private class FrameMemory<K, V : Any>(
    private val limit: Long, private val size: (V) -> Long,
    private val retain: (V) -> Boolean, private val release: (V) -> Unit,
) {
    private val entries = LinkedHashMap<K, V>(8, 0.75f, true)
    private var bytes = 0L
    private var closed = false

    @Synchronized operator fun get(key: K): V? = entries[key]

    @Synchronized fun acquire(key: K): V? = entries[key]?.takeIf(retain)

    @Synchronized fun remember(key: K, frame: V) {
        val weight = size(frame)
        if (closed || weight > limit || !retain(frame)) return
        entries.put(key, frame)?.let {
            bytes -= size(it)
            release(it)
        }
        bytes += weight
        val oldest = entries.values.iterator()
        while (bytes > limit || entries.size > 8) {
            val removed = oldest.next()
            oldest.remove()
            bytes -= size(removed)
            release(removed)
        }
    }

    @Synchronized fun close() {
        closed = true
        entries.values.forEach(release)
        entries.clear()
        bytes = 0
    }
}

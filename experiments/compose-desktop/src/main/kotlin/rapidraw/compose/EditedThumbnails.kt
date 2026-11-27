package rapidraw.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.sun.jna.Pointer
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.io.path.extension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel

internal data class ThumbnailEdits(val edit: Edit, val healing: HealingRecipe)

internal class EditedThumbnails {
    private val job = SupervisorJob()
    private val worker = CoroutineScope(job + Dispatchers.IO.limitedParallelism(1))
    private var renderer: Pointer? = null
    private val memory = object : LinkedHashMap<String, ImageBitmap>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean = size > 96
    }
    private val directory = (
        System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".cache")
    ).resolve("rapidraw-compose").resolve("edited-thumbnails-v1")
    private val trace = System.getenv("RAPIDRAW_COMPOSE_TRACE") != null

    init {
        job.invokeOnCompletion {
            renderer?.let { context ->
                thread(name = "close-thumbnail-renderer", isDaemon = true) {
                    nativeImages.thumbnail_renderer_destroy(context)
                }
            }
        }
    }

    suspend fun load(id: PhotoId, edits: ThumbnailEdits, activeRaw: DevelopedRaw?): ImageBitmap? {
        val request = worker.async {
            try {
                loadImage(id, edits, activeRaw)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (trace) System.err.println("edited_thumbnail: ${failure.message}")
                null
            }
        }
        return try {
            request.await()
        } finally {
            request.cancel()
        }
    }

    private fun loadImage(id: PhotoId, edits: ThumbnailEdits, activeRaw: DevelopedRaw?): ImageBitmap {
        val stamp = ImageSourceStamp.read(id.source)
        val sourceKey = stamp.toString()
        val values = edits.edit.native()
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(sourceKey.toByteArray(Charsets.UTF_8))
        val recipe = ByteBuffer.allocate(Int.SIZE_BYTES + values.size * Float.SIZE_BYTES)
        recipe.putInt(id.copy)
        for (value in values) recipe.putFloat(value)
        digest.update(recipe.array())
        if (edits.healing != HealingRecipe.Empty) digest.update(edits.healing.json.toByteArray(Charsets.UTF_8))
        val key = HexFormat.of().formatHex(digest.digest())

        memory[key]?.let { return it }
        val cache = directory.resolve("$key.png")
        val cached = runCatching { if (Files.isRegularFile(cache)) ImageIO.read(cache.toFile()) else null }.getOrNull()
        if (cached != null && cached.width <= thumbnailEdge && cached.height <= thumbnailEdge) {
            if (trace) System.err.println("edited_thumbnail: disk cache hit")
            return cached.toComposeImageBitmap().also { memory[key] = it }
        }

        val context = renderer ?: (nativeImages.thumbnail_renderer_create()
            ?: error(nativeImages.image_error() ?: "Could not start the thumbnail renderer."))
            .also { renderer = it }
        val bytes = ByteArray(thumbnailEdge * thumbnailEdge * 4)
        val size = IntArray(2)
        fun render(frame: Pointer?) = nativeImages.thumbnail_renderer_render_v2(
            context, id.source.toString(), sourceKey, frame, values, values.size.toLong(),
            edits.healing.json, bytes, bytes.size.toLong(), size,
        )
        val status = activeRaw?.takeIf { it.sourceStamp == stamp }?.withFrame(::render) ?: render(null)
        checkNative(status, "Could not render the edited thumbnail.")
        check(ImageSourceStamp.read(id.source) == stamp) { "The thumbnail source changed during rendering." }
        val (width, height) = size
        check(width in 1..thumbnailEdge && height in 1..thumbnailEdge)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val pixels = (image.raster.dataBuffer as DataBufferInt).data
        for (index in pixels.indices) {
            val offset = index * 4
            val red = bytes[offset].toInt() and 255
            val green = bytes[offset + 1].toInt() and 255
            val blue = bytes[offset + 2].toInt() and 255
            pixels[index] = (red shl 16) or (green shl 8) or blue
        }
        runCatching { cacheImage(cache, image) }
        return image.toComposeImageBitmap().also { memory[key] = it }
    }

    private fun cacheImage(destination: Path, image: BufferedImage) {
        Files.createDirectories(directory)
        val temporary = Files.createTempFile(directory, "render-", ".tmp")
        try {
            check(ImageIO.write(image, "png", temporary.toFile()))
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
        val entries = Files.list(directory).use { paths ->
            paths.filter { it.extension == "png" && Files.isRegularFile(it) }.toList()
        }
        if (entries.size > 512) {
            entries.map { it to Files.getLastModifiedTime(it) }
                .sortedByDescending { it.second }.drop(512)
                .forEach { Files.deleteIfExists(it.first) }
        }
    }

    fun close() = worker.cancel()
}

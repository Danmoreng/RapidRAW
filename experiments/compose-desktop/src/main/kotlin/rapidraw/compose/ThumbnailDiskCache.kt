package rapidraw.compose

import java.awt.image.BufferedImage
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.io.path.extension

internal class ThumbnailDiskCache(name: String, private val maximumEntries: Int) {
    private val directory = composeCacheDirectory.resolve(name)
    private val writes = AtomicInteger()

    fun read(key: String): BufferedImage? = runCatching {
        val path = directory.resolve("$key.png")
        if (Files.isRegularFile(path)) ImageIO.read(path.toFile())?.takeIf {
            it.width in 1..thumbnailEdge && it.height in 1..thumbnailEdge
        } else null
    }.getOrNull()

    fun write(key: String, image: BufferedImage) {
        runCatching {
            Files.createDirectories(directory)
            val destination = directory.resolve("$key.png")
            val temporary = Files.createTempFile(directory, "thumbnail-", ".tmp")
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
            if (writes.getAndIncrement() % 32 == 0) prune()
        }
    }

    private fun prune() {
        val entries = Files.list(directory).use { paths ->
            paths.filter { it.extension == "png" && Files.isRegularFile(it) }.toList()
        }
        if (entries.size <= maximumEntries) return
        entries.mapNotNull { path ->
            runCatching { path to Files.getLastModifiedTime(path) }.getOrNull()
        }.sortedByDescending { it.second }.drop(maximumEntries).forEach {
            Files.deleteIfExists(it.first)
        }
    }
}

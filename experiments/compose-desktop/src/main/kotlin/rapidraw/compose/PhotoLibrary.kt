package rapidraw.compose

import com.drew.imaging.ImageMetadataReader
import com.drew.metadata.exif.ExifIFD0Directory
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream
import kotlin.math.max
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlinx.coroutines.Dispatchers

internal enum class PhotoFormat(val label: String) {
    Raw("CR3"),
    Jpeg("JPEG"),
    Png("PNG"),
}

internal data class Photo(val path: Path, val format: PhotoFormat, val raster: Path?, val storedRating: Int = 0) {
    val name: String get() = path.name

    val previewLabel: String
        get() = when (format) {
            PhotoFormat.Raw -> if (raster == null) "RAW development pending" else "JPEG companion"
            PhotoFormat.Jpeg -> "JPEG preview"
            PhotoFormat.Png -> "PNG preview"
        }
}

private fun photoFormat(path: Path): PhotoFormat? = when (path.extension.lowercase(Locale.ROOT)) {
    "cr3" -> PhotoFormat.Raw
    "jpg", "jpeg" -> PhotoFormat.Jpeg
    "png" -> PhotoFormat.Png
    else -> null
}

internal fun scanPhotos(folder: Path): List<Photo> {
    val files = Files.list(folder).use { entries ->
        entries.filter { photoFormat(it) != null && Files.isRegularFile(it) }.toList()
    }.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.name }))
    val rawStems = files.filter { photoFormat(it) == PhotoFormat.Raw }
        .mapTo(mutableSetOf()) { it.nameWithoutExtension }
    val companions = files.filter { photoFormat(it) == PhotoFormat.Jpeg }
        .filter { it.nameWithoutExtension in rawStems }
        .groupBy { it.nameWithoutExtension }
        .mapValues { (_, matches) -> matches.first() }
    val pairedJpegs = companions.values.toHashSet()

    return files.mapNotNull { path ->
        when (val format = photoFormat(path)) {
            PhotoFormat.Raw -> Photo(path, format, companions[path.nameWithoutExtension])
            PhotoFormat.Jpeg -> if (path in pairedJpegs) null else Photo(path, format, path)
            PhotoFormat.Png -> Photo(path, format, path)
            null -> null
        }
    }
}

internal interface PreviewImage {
    val width: Int
    val height: Int
    val sourceWidth: Int
    val sourceHeight: Int
    val mode: Int
    fun dispose() {}
}

internal data class PreviewPixels(
    override val width: Int,
    override val height: Int,
    override val sourceWidth: Int,
    override val sourceHeight: Int,
    val rgba: ByteArray,
    override val mode: Int = 2,
) : PreviewImage

internal val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(2)

internal fun loadPreview(path: Path): PreviewPixels {
    val (image, sourceWidth, sourceHeight) = readRaster(path, 2400)
    val rgba = ByteArray(image.width * image.height * 4)
    val row = IntArray(image.width)
    var index = 0
    for (y in 0 until image.height) {
        image.getRGB(0, y, image.width, 1, row, 0, image.width)
        for (argb in row) {
            rgba[index++] = (argb shr 16).toByte()
            rgba[index++] = (argb shr 8).toByte()
            rgba[index++] = argb.toByte()
            rgba[index++] = (argb ushr 24).toByte()
        }
    }
    return PreviewPixels(image.width, image.height, sourceWidth, sourceHeight, rgba)
}

internal fun loadThumbnail(path: Path): BufferedImage = readRaster(path, 224).image

private data class Raster(val image: BufferedImage, val width: Int, val height: Int)

private fun readRaster(path: Path, limit: Int): Raster {
    val orientation = if (photoFormat(path) == PhotoFormat.Jpeg) {
        try {
            ImageMetadataReader.readMetadata(path.toFile())
                .getFirstDirectoryOfType(ExifIFD0Directory::class.java)
                ?.getInteger(ExifIFD0Directory.TAG_ORIENTATION) ?: 1
        } catch (_: Exception) {
            1
        }
    } else {
        1
    }

    FileImageInputStream(path.toFile()).use { input ->
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull()
            ?: error("Unsupported or damaged image.")
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            check(width > 0 && height > 0) { "Invalid image dimensions." }
            val step = (max(width, height) - 1) / limit + 1
            val params = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
            val image = orient(reader.read(0, params), orientation)
            return if (orientation in 5..8) Raster(image, height, width) else Raster(image, width, height)
        } finally {
            reader.dispose()
        }
    }
}

private fun orient(image: BufferedImage, orientation: Int): BufferedImage {
    val width = image.width.toDouble()
    val height = image.height.toDouble()
    val transform = when (orientation) {
        2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, width, 0.0)
        3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, width, height)
        4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, height)
        5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
        6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, height, 0.0)
        7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, height, width)
        8 -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, width)
        else -> return image
    }
    val result = if (orientation in 5..8) {
        BufferedImage(image.height, image.width, BufferedImage.TYPE_INT_ARGB)
    } else {
        BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
    }
    val graphics = result.createGraphics()
    try {
        graphics.drawImage(image, transform, null)
        return result
    } finally {
        graphics.dispose()
    }
}

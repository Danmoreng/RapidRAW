package rapidraw.compose

import com.drew.imaging.ImageMetadataReader
import com.drew.metadata.exif.ExifIFD0Directory
import com.drew.metadata.exif.ExifSubIFDDirectory
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.HexFormat
import java.util.Locale
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlinx.coroutines.Dispatchers

internal enum class PhotoFormat(val label: String) {
    Raw("CR3"),
    Jpeg("JPEG"),
    Png("PNG"),
}

internal enum class PhotoFlag(val label: String, val badge: String) {
    None("Unflagged", ""), Pick("Picked", "⚑"), Reject("Rejected", "×"),
}

internal enum class PhotoColorLabel(val label: String) {
    None("No color label"), Red("Red"), Yellow("Yellow"), Green("Green"), Blue("Blue"), Purple("Purple"),
}

internal data class PhotoOrganization(
    val color: PhotoColorLabel = PhotoColorLabel.None,
    val tags: List<String> = emptyList(),
)

internal enum class TagChange { Replace, Add, Remove }

internal fun normalizedPhotoTags(tags: Sequence<String>): List<String> = tags
    .map(String::trim)
    .filter { it.isNotEmpty() && '\u0000' !in it }
    .distinctBy { it.lowercase(Locale.ROOT) }
    .toList()

internal enum class FlagFilter(val label: String) {
    All("All flags"), Picks("Picked"), HideRejected("Hide rejected"), Rejected("Rejected");

    fun accepts(flag: PhotoFlag): Boolean = when (this) {
        All -> true
        Picks -> flag == PhotoFlag.Pick
        HideRejected -> flag != PhotoFlag.Reject
        Rejected -> flag == PhotoFlag.Reject
    }
}

internal data class PhotoId(val source: Path, val copy: Int = 0) {
    val sidecar: Path get() {
        val copySuffix = if (copy == 0) "" else ".vc-$copy"
        return source.resolveSibling("${source.name}$copySuffix.rrcompose.json")
    }
    val name: String get() = if (copy == 0) source.name else "${source.name} · Copy $copy"
    val exportStem: String get() = if (copy == 0) source.nameWithoutExtension
        else "${source.nameWithoutExtension}_VC${copy.toString().padStart(2, '0')}"
}

internal data class Photo(
    val id: PhotoId, val format: PhotoFormat, val raster: Path?,
    val storedRating: Int = 0, val storedFlag: PhotoFlag = PhotoFlag.None,
    val storedEdit: Edit? = null,
    val storedFromSidecar: Boolean = false,
    val storedHealing: HealingRecipe = HealingRecipe.Empty,
    val storedMasks: List<LocalMask> = emptyList(),
    val storedOrganization: PhotoOrganization = PhotoOrganization(),
    val catalogVersion: CatalogVersion? = null,
    val available: Boolean = true,
    val recipeError: String? = null,
    val capture: CaptureMetadata = CaptureMetadata(),
) {
    val path: Path get() = id.source
    val name: String get() = id.name

    val previewLabel: String
        get() = when {
            !available -> "Photo unavailable"
            recipeError != null -> "Unsupported recipe"
            format == PhotoFormat.Raw -> if (raster == null) "RAW development pending" else "JPEG companion"
            format == PhotoFormat.Jpeg -> "JPEG preview"
            else -> "PNG preview"
        }

    val editable: Boolean get() = available && recipeError == null
    val unreadableEdits: Boolean get() = recipeError != null || storedFromSidecar && storedEdit == null

    fun withSavedRecipe(saved: SavedRecipe?): Photo = copy(
        storedRating = saved?.recipe?.rating ?: 0,
        storedFlag = saved?.recipe?.flag ?: PhotoFlag.None,
        storedEdit = saved?.recipe?.edit,
        storedFromSidecar = saved?.exists != false,
        storedHealing = saved?.recipe?.healing ?: HealingRecipe.Empty,
        storedMasks = saved?.recipe?.masks.orEmpty(),
        storedOrganization = saved?.recipe?.organization ?: PhotoOrganization(),
    )
}

internal enum class PhotoColumn(val label: String) {
    Name("Photo"), Captured("Captured"), Iso("ISO"), Aperture("Aperture"), Shutter("Shutter"), FocalLength("Focal length"),
}

internal data class PhotoSort(val column: PhotoColumn, val descending: Boolean = false) {
    val label: String get() = when (column) {
        PhotoColumn.Name -> if (descending) "Name Z–A" else "Name A–Z"
        PhotoColumn.Captured -> if (descending) "Newest capture first" else "Oldest capture first"
        else -> "${column.label} ${if (descending) "↓" else "↑"}"
    }

    fun order(photos: List<Photo>, metadata: Map<Path, PhotoMetadata>): List<Photo> {
        val name = compareBy<Photo>({ it.path.name.lowercase(Locale.ROOT) }, { it.path.name })
        val byName = name.thenBy { it.id.copy }
        fun <T : Comparable<T>> exif(value: (PhotoMetadata) -> T?): Comparator<Photo> {
            val direction = if (descending) reverseOrder<T>() else naturalOrder()
            return compareBy<Photo, T?>(nullsLast(direction)) { metadata[it.path]?.let(value) }.then(byName)
        }
        val order = when (column) {
            PhotoColumn.Name -> if (descending) name.reversed().thenBy { it.id.copy } else byName
            PhotoColumn.Captured -> exif(PhotoMetadata::captured)
            PhotoColumn.Iso -> exif(PhotoMetadata::iso)
            PhotoColumn.Aperture -> exif(PhotoMetadata::aperture)
            PhotoColumn.Shutter -> exif(PhotoMetadata::seconds)
            PhotoColumn.FocalLength -> exif(PhotoMetadata::focalLength)
        }
        return photos.sortedWith(order)
    }

    companion object {
        val NameAscending = PhotoSort(PhotoColumn.Name)
        val choices = listOf(
            NameAscending, PhotoSort(PhotoColumn.Name, true),
            PhotoSort(PhotoColumn.Captured, true), PhotoSort(PhotoColumn.Captured),
        ) + PhotoColumn.entries.drop(2).flatMap { listOf(PhotoSort(it), PhotoSort(it, true)) }
    }
}

internal data class PhotoMetadata(
    val captured: LocalDateTime?, val seconds: Double?, val aperture: Double?,
    val iso: Int?, val focalLength: Double?, val camera: String?,
) {
    val shutterLabel: String? get() = seconds?.let(ExposureFilter.Shutter.format)
    val apertureLabel: String? get() = aperture?.let(ExposureFilter.Aperture.format)
    val focalLengthLabel: String? get() = focalLength?.let(ExposureFilter.FocalLength.format)
    val captureLabel: String? get() = captured?.toString()?.replace('T', ' ')
    val settings: String get() = listOfNotNull(shutterLabel, apertureLabel, iso?.let { "ISO $it" }, focalLengthLabel)
        .joinToString(" · ")

}

internal fun readPhotoMetadata(photo: Photo): PhotoMetadata {
    fun Double.positive() = takeIf { it.isFinite() && it > 0.0 }
    if (photo.format == PhotoFormat.Raw) {
        val timestamp = ByteArray(20)
        val values = DoubleArray(4)
        val identity = ByteArray(256)
        checkNative(nativeImages.raw_photo_metadata_v2(photo.path.toString(), timestamp, values, identity),
            "Could not read RAW metadata.")
        val camera = identity.toString(Charsets.UTF_8).substringBefore('\u0000').split('\n', limit = 2)
        return PhotoMetadata(
            parseExifTime(timestamp.toString(Charsets.US_ASCII).trimEnd('\u0000')),
            values[0].positive(), values[1].positive(), values[2].positive()?.roundToInt(), values[3].positive(),
            cameraLabel(camera.firstOrNull(), camera.getOrNull(1)),
        )
    }
    val metadata = ImageMetadataReader.readMetadata(photo.path.toFile())
    val exif = metadata.getFirstDirectoryOfType(ExifSubIFDDirectory::class.java)
    val ifd0 = metadata.getFirstDirectoryOfType(ExifIFD0Directory::class.java)
    return PhotoMetadata(
        parseExifTime(exif?.getString(ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL))
            ?: parseExifTime(exif?.getString(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED))
            ?: parseExifTime(ifd0?.getString(ExifIFD0Directory.TAG_DATETIME)),
        exif?.getDoubleObject(ExifSubIFDDirectory.TAG_EXPOSURE_TIME)?.positive(),
        exif?.getDoubleObject(ExifSubIFDDirectory.TAG_FNUMBER)?.positive(),
        exif?.getInteger(ExifSubIFDDirectory.TAG_ISO_EQUIVALENT)?.takeIf { it > 0 },
        exif?.getDoubleObject(ExifSubIFDDirectory.TAG_FOCAL_LENGTH)?.positive(),
        cameraLabel(ifd0?.getString(ExifIFD0Directory.TAG_MAKE), ifd0?.getString(ExifIFD0Directory.TAG_MODEL)),
    )
}

internal fun photoFormat(path: Path): PhotoFormat? = when (path.extension.lowercase(Locale.ROOT)) {
    "cr3" -> PhotoFormat.Raw
    "jpg", "jpeg" -> PhotoFormat.Jpeg
    "png" -> PhotoFormat.Png
    else -> null
}

internal fun scanPhotos(folder: Path): List<Photo> {
    val entries = Files.list(folder).use { it.toList() }
    val files = entries.filter { photoFormat(it) != null && Files.isRegularFile(it) }
    val copies = entries.mapNotNull { path ->
        val suffix = ".rrcompose.json"
        if (!path.name.endsWith(suffix)) return@mapNotNull null
        val variant = path.name.removeSuffix(suffix)
        val separator = variant.lastIndexOf(".vc-")
        if (separator <= 0) return@mapNotNull null
        val copy = variant.substring(separator + 4).toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val id = PhotoId(path.resolveSibling(variant.substring(0, separator)), copy)
        id.takeIf { it.sidecar == path && Files.isRegularFile(path) }
    }.groupBy { it.source }
    return pairPhotoCompanions(files.flatMap { path ->
        val format = checkNotNull(photoFormat(path))
        val variants = copies[path].orEmpty()
        val raster = if (format == PhotoFormat.Raw) null else path
        (listOf(PhotoId(path)) + variants).map { id -> Photo(id, format, raster) }
    })
}

internal fun pairPhotoCompanions(photos: List<Photo>, include: PhotoId? = null): List<Photo> {
    val rawStems = photos.asSequence().filter { it.format == PhotoFormat.Raw }
        .map { it.path.nameWithoutExtension }.toSet()
    val companions = photos.asSequence().filter { it.format == PhotoFormat.Jpeg && it.available }
        .map { it.path }.distinct().filter { it.nameWithoutExtension in rawStems }
        .groupBy { it.nameWithoutExtension }
        .mapValues { (_, matches) -> matches.minBy { it.name } }
    val pairedJpegs = companions.values.toHashSet()
    return photos.groupBy { it.path }.flatMap { (path, variants) ->
        val first = variants.first()
        if (first.format == PhotoFormat.Raw) {
            variants.map { it.copy(raster = companions[path.nameWithoutExtension]) }
        } else if (path in pairedJpegs && variants.size == 1 && first.id != include && !first.storedFromSidecar &&
            first.storedRating == 0 && first.storedFlag == PhotoFlag.None && first.storedOrganization == PhotoOrganization()
        ) {
            emptyList()
        } else {
            variants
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

internal fun loadPreview(path: Path, textureLimit: Int = 2400): PreviewPixels {
    val edge = if (photoFormat(path) == PhotoFormat.Jpeg) textureLimit.takeIf { it > 0 } ?: 8192 else 2400
    val (image, sourceWidth, sourceHeight) = readRaster(path, edge)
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

internal const val thumbnailEdge = 320

internal data class ImageSourceStamp(val source: Path, val modified: FileTime, val bytes: Long, val fileKey: String?) {
    companion object {
        fun read(path: Path): ImageSourceStamp {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
            return ImageSourceStamp(path, attrs.lastModifiedTime(), attrs.size(), attrs.fileKey()?.toString())
        }
    }
}

private val thumbnails = object : LinkedHashMap<ImageSourceStamp, BufferedImage>(96, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ImageSourceStamp, BufferedImage>?): Boolean = size > 96
}
private val thumbnailDiskCache = ThumbnailDiskCache("gallery-thumbnails-v1", 2048)

internal fun loadThumbnail(photo: Photo): BufferedImage {
    val path = photo.raster ?: photo.path
    val key = ImageSourceStamp.read(path)
    synchronized(thumbnails) { thumbnails[key]?.let { return it } }
    val digest = MessageDigest.getInstance("SHA-256").digest(key.toString().toByteArray(Charsets.UTF_8))
    val cacheKey = HexFormat.of().formatHex(digest)
    thumbnailDiskCache.read(cacheKey)?.let { image ->
        synchronized(thumbnails) { thumbnails[key] = image }
        return image
    }
    val image = if (photo.raster != null) {
        readRasterThumbnail(photo.raster)
    } else {
        val pixels = ByteArray(thumbnailEdge * thumbnailEdge * 3)
        val dimensions = IntArray(2)
        checkNative(nativeImages.raw_thumbnail(path.toString(), pixels, pixels.size.toLong(), dimensions),
            "Could not load embedded RAW thumbnail.")
        BufferedImage(dimensions[0], dimensions[1], BufferedImage.TYPE_3BYTE_BGR).apply {
            val target = (raster.dataBuffer as DataBufferByte).data
            pixels.copyInto(target, endIndex = target.size)
        }
    }
    check(ImageSourceStamp.read(path) == key) { "The thumbnail source changed during loading." }
    synchronized(thumbnails) { thumbnails[key] = image }
    thumbnailDiskCache.write(cacheKey, image)
    return image
}

private data class Raster(val image: BufferedImage, val width: Int, val height: Int)

private fun readRasterThumbnail(path: Path): BufferedImage {
    if (photoFormat(path) == PhotoFormat.Jpeg) {
        runCatching {
            readLargeJpegThumbnail(path)?.let { preview ->
                MemoryCacheImageInputStream(ByteArrayInputStream(preview)).use { input ->
                    val image = readRaster(input, 2 * thumbnailEdge, jpegOrientation(path)).image
                    scaleThumbnail(image)
                }
            }
        }.getOrNull()?.let { return it }
    }
    return readRaster(path, thumbnailEdge).image
}

private fun scaleThumbnail(image: BufferedImage): BufferedImage {
    val edge = max(image.width, image.height)
    if (edge <= thumbnailEdge) return image
    val scale = thumbnailEdge.toDouble() / edge
    val width = (image.width * scale).roundToInt().coerceAtLeast(1)
    val height = (image.height * scale).roundToInt().coerceAtLeast(1)
    return BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
        val graphics = createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(image, 0, 0, width, height, null)
        } finally {
            graphics.dispose()
        }
    }
}

private fun jpegOrientation(path: Path): Int = runCatching {
    ImageMetadataReader.readMetadata(path.toFile())
        .getFirstDirectoryOfType(ExifIFD0Directory::class.java)
        ?.getInteger(ExifIFD0Directory.TAG_ORIENTATION)
}.getOrNull() ?: 1

private fun readRaster(path: Path, limit: Int): Raster {
    val orientation = if (photoFormat(path) == PhotoFormat.Jpeg) jpegOrientation(path) else 1
    FileImageInputStream(path.toFile()).use { input ->
        return readRaster(input, limit, orientation)
    }
}

private fun readRaster(input: ImageInputStream, limit: Int, orientation: Int): Raster {
    val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull()
        ?: error("Unsupported or damaged image.")
    try {
        reader.setInput(input, true, true)
        val width = reader.getWidth(0)
        val height = reader.getHeight(0)
        check(width > 0 && height > 0) { "Invalid image dimensions." }
        var step = (max(width, height) - 1) / limit + 1
        val maxPixels = (Runtime.getRuntime().maxMemory() / 32).coerceIn(6_000_000L, 100_000_000L)
        while (((width - 1L) / step + 1) * ((height - 1L) / step + 1) > maxPixels) step++
        val params = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
        val image = orient(reader.read(0, params), orientation)
        return if (orientation in 5..8) Raster(image, height, width) else Raster(image, width, height)
    } finally {
        reader.dispose()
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

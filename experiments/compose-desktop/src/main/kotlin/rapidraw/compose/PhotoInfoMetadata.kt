package rapidraw.compose

import com.adobe.internal.xmp.XMPConst
import com.adobe.internal.xmp.XMPMeta
import com.adobe.internal.xmp.XMPMetaFactory
import com.adobe.internal.xmp.options.ParseOptions
import com.drew.imaging.ImageMetadataReader
import com.drew.metadata.exif.ExifDirectoryBase
import com.drew.metadata.exif.ExifIFD0Directory
import com.drew.metadata.exif.ExifSubIFDDirectory
import com.drew.metadata.exif.GpsDirectory
import com.drew.metadata.iptc.IptcDirectory
import com.drew.metadata.xmp.XmpDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.name
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class PhotoInfoMetadata(
    val sourceBytes: Long?,
    val lens: String?,
    val author: String?,
    val title: String?,
    val copyright: String?,
    val comment: String?,
    val coordinates: String?,
    val exif: List<Pair<String, String>>,
)

internal fun readPhotoInfoMetadata(photo: Photo): PhotoInfoMetadata {
    val path = photo.path
    val size = runCatching { Files.size(path) }.getOrNull()
    val sidecar = xmpSidecar(path)
    if (photo.format == PhotoFormat.Raw) {
        val result = nativeImages.raw_photo_details_json(path.toString())?.let { pointer ->
            try {
                Json.parseToJsonElement(pointer.getString(0, "UTF-8")).jsonObject
            } finally {
                nativeImages.raw_photo_details_free(pointer)
            }
        }
        val fields = result?.get("exif") as? JsonObject ?: JsonObject(emptyMap())
        val coords = (result?.get("coordinates") as? JsonArray)?.mapNotNull { it.jsonPrimitive.doubleOrNull }
        val embedded = (result?.get("xmp") as? JsonPrimitive)?.contentOrNull?.let { packet ->
            runCatching { XMPMetaFactory.parseFromString(packet, ParseOptions().setDisallowDoctype(true)) }.getOrNull()
        }
        fun field(key: String) = (fields[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        fun descriptive(key: String) = xmp(sidecar, key) ?: xmp(embedded, key)
        return PhotoInfoMetadata(size, field("lens_model"),
            descriptive("creator") ?: field("artist") ?: field("owner_name"),
            descriptive("title"), descriptive("rights") ?: field("copyright"),
            descriptive("description") ?: field("user_comment"),
            coords?.takeIf { it.size == 2 }?.let { coordinates(it[0], it[1]) }, rawExifRows(fields))
    }
    val metadata = runCatching { ImageMetadataReader.readMetadata(path.toFile()) }.getOrNull()
    val embedded = metadata?.getFirstDirectoryOfType(XmpDirectory::class.java)?.xmpMeta
    val exif0 = metadata?.getFirstDirectoryOfType(ExifIFD0Directory::class.java)
    val exif = metadata?.getFirstDirectoryOfType(ExifSubIFDDirectory::class.java)
    val iptc = metadata?.getFirstDirectoryOfType(IptcDirectory::class.java)
    val gps = metadata?.getFirstDirectoryOfType(GpsDirectory::class.java)?.geoLocation
    fun descriptive(key: String) = xmp(sidecar, key) ?: xmp(embedded, key)
    val rows = metadata?.directories?.toList().orEmpty().filter { it is ExifDirectoryBase || it is GpsDirectory }.flatMap { directory ->
        directory.tags.mapNotNull { tag ->
            tag.takeIf { it.hasTagName() }?.description?.takeIf(String::isNotBlank)
                ?.let { "${directory.name} · ${tag.tagName}" to it }
        }
    }
    return PhotoInfoMetadata(size, exif?.getDescription(ExifSubIFDDirectory.TAG_LENS_MODEL),
        descriptive("creator") ?: iptc?.getString(IptcDirectory.TAG_BY_LINE) ?: exif0?.getString(ExifIFD0Directory.TAG_ARTIST),
        descriptive("title") ?: iptc?.getString(IptcDirectory.TAG_OBJECT_NAME) ?: exif0?.getDescription(ExifIFD0Directory.TAG_WIN_TITLE),
        descriptive("rights") ?: iptc?.getString(IptcDirectory.TAG_COPYRIGHT_NOTICE) ?: exif0?.getString(ExifIFD0Directory.TAG_COPYRIGHT),
        descriptive("description") ?: iptc?.getString(IptcDirectory.TAG_CAPTION)
            ?: exif?.getDescription(ExifSubIFDDirectory.TAG_USER_COMMENT)
            ?: exif0?.getString(ExifIFD0Directory.TAG_IMAGE_DESCRIPTION),
        gps?.let { coordinates(it.latitude, it.longitude) }, rows)
}

private fun xmpSidecar(path: Path): XMPMeta? {
    val sibling = path.resolveSibling(path.name.substringBeforeLast('.') + ".xmp")
    return runCatching {
        if (!Files.isRegularFile(sibling) || Files.size(sibling) > 2 * 1024 * 1024L) return null
        Files.newInputStream(sibling).use { XMPMetaFactory.parse(it, ParseOptions().setDisallowDoctype(true)) }
    }.getOrNull()
}

private fun xmp(metadata: XMPMeta?, key: String): String? = runCatching {
    when (key) {
        "creator" -> metadata?.getArrayItem(XMPConst.NS_DC, key, 1)?.value
        else -> metadata?.getLocalizedText(XMPConst.NS_DC, key, null, XMPConst.X_DEFAULT)?.value
    }?.takeIf(String::isNotBlank)
}.getOrNull()

private fun coordinates(latitude: Double, longitude: Double): String? =
    if (latitude in -90.0..90.0 && longitude in -180.0..180.0) {
        String.format(Locale.ROOT, "%.6f, %.6f", latitude, longitude)
    } else null

private fun rawExifRows(fields: JsonObject): List<Pair<String, String>> = buildList {
    for ((key, value) in fields) {
        if (key == "gps" && value is JsonObject) {
            for ((gpsKey, gpsValue) in value) displayExif(gpsValue)?.let { add(exifLabel(gpsKey) to it) }
        } else displayExif(value)?.let { add(exifLabel(key) to it) }
    }
}

private fun exifLabel(key: String) = key.replace('_', ' ').replaceFirstChar(Char::uppercase)

private fun displayExif(value: JsonElement): String? = when (value) {
    is JsonPrimitive -> value.contentOrNull?.takeIf(String::isNotBlank)
    is JsonArray -> value.mapNotNull(::displayExif).joinToString(", ").takeIf(String::isNotBlank)
    is JsonObject -> if ("n" in value && "d" in value) "${value["n"]}/${value["d"]}" else null
}

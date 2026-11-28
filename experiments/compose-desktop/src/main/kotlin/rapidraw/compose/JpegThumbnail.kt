package rapidraw.compose

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import javax.imageio.stream.FileImageInputStream

private const val mpfIdentifier = 0x4d504600
private const val mpEntryTag = 0xb002
private const val mpEntrySize = 16
private const val thumbnailByteLimit = 16 * 1024 * 1024

/** Read a CIPA MPF large thumbnail by seeking past the primary JPEG. */
internal fun readLargeJpegThumbnail(path: Path): ByteArray? =
    FileImageInputStream(path.toFile()).use { input ->
        if (input.readUnsignedShort() != 0xffd8) return null
        while (input.streamPosition < input.length()) {
            if (input.readUnsignedByte() != 0xff) return null
            var marker = input.readUnsignedByte()
            while (marker == 0xff) marker = input.readUnsignedByte()
            if (marker < 0xc0 || marker in 0xd0..0xda) return null

            val size = input.readUnsignedShort() - 2
            val end = input.streamPosition + size
            if (size < 0 || end > input.length()) return null
            if (marker == 0xe2 && size >= 12 && input.readInt() == mpfIdentifier) {
                val tiffStart = input.streamPosition
                val index = ByteArray(size - 4).also(input::readFully)
                val thumbnail = findLargeThumbnail(index) ?: return null
                val offset = tiffStart + thumbnail.offset
                if (offset < end || thumbnail.size > input.length() - offset) return null
                input.seek(offset)
                if (input.readUnsignedShort() != 0xffd8) return null
                input.seek(offset)
                return ByteArray(thumbnail.size).also(input::readFully)
            }
            input.seek(end)
        }
        null
    }

private data class MpThumbnail(val offset: Long, val size: Int)

private fun findLargeThumbnail(index: ByteArray): MpThumbnail? {
    val tiff = ByteBuffer.wrap(index)
    tiff.order(when (tiff.getShort(0).toInt()) {
        0x4949 -> ByteOrder.LITTLE_ENDIAN
        0x4d4d -> ByteOrder.BIG_ENDIAN
        else -> return null
    })
    if (tiff.getShort(2).toInt() != 42) return null
    val ifd = tiff.getInt(4)
    if (ifd !in 8..index.size - 2) return null
    val entries = tiff.getShort(ifd).toInt() and 0xffff
    val firstEntry = ifd + 2
    if (entries > (index.size - firstEntry) / 12) return null
    val tag = (0 until entries).asSequence().map { firstEntry + it * 12 }
        .firstOrNull { (tiff.getShort(it).toInt() and 0xffff) == mpEntryTag } ?: return null
    if (tiff.getShort(tag + 2).toInt() != 7) return null
    val length = tiff.getInt(tag + 4)
    val start = tiff.getInt(tag + 8)
    if (start !in 8..index.size || length !in (2 * mpEntrySize)..(index.size - start) ||
        length % mpEntrySize != 0
    ) return null
    return ((start + mpEntrySize) until (start + length) step mpEntrySize).firstNotNullOfOrNull { entry ->
        val type = tiff.getInt(entry) and 0x07ffffff
        val size = tiff.getInt(entry + 4)
        val offset = Integer.toUnsignedLong(tiff.getInt(entry + 8))
        // The mask retains the JPEG format bits and excludes MP dependency flags.
        if (type in 0x010001..0x010002 && size in 2..thumbnailByteLimit && offset > 0) {
            MpThumbnail(offset, size)
        } else null
    }
}

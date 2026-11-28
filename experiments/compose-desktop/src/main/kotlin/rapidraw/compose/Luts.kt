package rapidraw.compose

import com.sun.jna.Pointer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.name

private val validLutId = Regex("[0-9a-f]{32}")

@JvmInline
internal value class LutId(val value: String) {
    init {
        require(validLutId.matches(value) && value.any { it != '0' })
    }
}

internal const val defaultLutIntensity = 100f

internal data class ColorLut(
    val asset: LutId? = null,
    val intensity: Float = defaultLutIntensity,
    val sceneReferred: Boolean = false,
) {
    fun writeNative(words: FloatArray, start: Int) {
        asset?.value?.chunked(4)?.forEachIndexed { index, code -> words[start + index] = code.toInt(16).toFloat() }
        words[start + 8] = intensity
        words[start + 9] = if (sceneReferred) 1f else 0f
    }
}

internal const val lutWords = 10

internal fun readColorLut(words: FloatArray, start: Int): ColorLut {
    val id = buildString {
        for (index in 0 until 8) append(words[start + index].toInt().toString(16).padStart(4, '0'))
    }
    return ColorLut(
        asset = id.takeIf { it.any { ch -> ch != '0' } }?.let(::LutId),
        intensity = words[start + 8],
        sceneReferred = words[start + 9] == 1f,
    )
}

internal data class LutEntry(val id: LutId, val name: String)

internal object Luts {
    private const val SUFFIX = ".rrlut"
    val directory get() = catalogDirectory.resolve("luts")
    val handle: Pointer by lazy {
        nativeImages.lut_store_create(directory.toString())
            ?: error(nativeImages.image_error() ?: "Could not open the LUT library.")
    }

    fun importFile(path: Path): LutId {
        val id = ShortArray(8)
        checkNative(nativeImages.lut_import(handle, path.toString(), id), "Could not import LUT.")
        return LutId(id.joinToString("") { it.toUShort().toString(16).padStart(4, '0') })
    }

    fun prepare(id: LutId) {
        checkNative(nativeImages.lut_prepare(handle, id.value), "The saved LUT is unavailable.")
    }

    fun entries(): List<LutEntry> = try {
        Files.list(directory).use { files ->
            files.iterator().asSequence().mapNotNull { path ->
                if (!path.name.endsWith(SUFFIX) || !Files.isRegularFile(path)) return@mapNotNull null
                val id = path.name.removeSuffix(SUFFIX)
                if (!validLutId.matches(id) || id.all { it == '0' }) return@mapNotNull null
                val bytes = ByteArray(512)
                val status = nativeImages.lut_name(handle, id, bytes)
                if (status != 0) return@mapNotNull null
                LutEntry(LutId(id), bytes.toString(Charsets.UTF_8).substringBefore('\u0000'))
            }.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.id.value })).toList()
        }
    } catch (_: NoSuchFileException) {
        emptyList()
    }
}

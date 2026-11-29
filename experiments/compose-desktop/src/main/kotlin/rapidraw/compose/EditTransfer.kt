package rapidraw.compose

import java.nio.file.Files
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.name

internal enum class AdjustmentGroup(val bit: Int, val label: String) {
    Light(1, "Light and RAW profile"),
    Color(2, "White balance and color tools"),
    Detail(4, "Sharpening and noise reduction"),
    Geometry(8, "Crop, straighten and rotation"),
    Lens(16, "Lens corrections");

    companion object {
        val standard = setOf(Light, Color, Detail)
    }
}

internal data class EditSelection(val edit: Edit, val groups: Set<AdjustmentGroup>) {
    fun applyTo(target: Edit, raw: Boolean): Edit {
        var result = target
        if (AdjustmentGroup.Light in groups) result = result.copy(
            exposure = edit.exposure,
            contrast = edit.contrast,
            highlights = edit.highlights,
            shadows = edit.shadows,
            blacks = edit.blacks,
            whites = edit.whites,
            brightness = edit.brightness,
            rawProfile = if (raw) edit.rawProfile else target.rawProfile,
        )
        if (AdjustmentGroup.Color in groups) result = result.copy(
            temperature = edit.temperature,
            tint = edit.tint,
            saturation = edit.saturation,
            vibrance = edit.vibrance,
            curves = edit.curves,
            mixer = edit.mixer,
            grading = edit.grading,
            monochrome = edit.monochrome,
            lut = edit.lut,
        )
        if (AdjustmentGroup.Detail in groups) result = result.copy(
            sharpening = edit.sharpening,
            sharpeningThreshold = edit.sharpeningThreshold,
            lumaNoiseReduction = edit.lumaNoiseReduction,
            colorNoiseReduction = edit.colorNoiseReduction,
            bm3d = edit.bm3d,
            clarity = edit.clarity,
            structure = edit.structure,
            dehaze = edit.dehaze,
        )
        if (AdjustmentGroup.Geometry in groups) result = result.copy(
            crop = edit.crop,
            cropAspect = edit.cropAspect,
            perspective = edit.perspective,
            angle = edit.angle,
            quarterTurns = edit.quarterTurns,
        )
        if (AdjustmentGroup.Lens in groups) result = result.copy(
            lensCorrections = if (raw) edit.lensCorrections else target.lensCorrections,
            chromaticAberrationRedCyan = edit.chromaticAberrationRedCyan,
            chromaticAberrationBlueYellow = edit.chromaticAberrationBlueYellow,
            defringePurple = edit.defringePurple,
            defringeGreen = edit.defringeGreen,
        )
        return result
    }
}

internal object Presets {
    private const val SUFFIX = ".rrpreset.json"
    private val directory get() = composeConfigDirectory.resolve("presets")

    fun names(): List<String> = try {
        Files.list(directory).use { files ->
            files.filter { Files.isRegularFile(it) && it.name.endsWith(SUFFIX) }
                .map { it.name.removeSuffix(SUFFIX) }.filter(::validName).sorted().toList()
        }
    } catch (_: NoSuchFileException) {
        emptyList()
    }

    fun validName(input: String): Boolean {
        val name = input.trim()
        return name.isNotEmpty() && name.toByteArray().size <= 120 && !name.startsWith('.') &&
            name.none { it == '/' || it == '\\' || Character.isISOControl(it) }
    }

    fun load(name: String): EditSelection {
        val values = FloatArray(Edit.NATIVE_LENGTH)
        val groups = IntArray(1)
        val path = path(name)
        checkNative(nativeImages.preset_load(path.toString(), values, Edit.NATIVE_LENGTH.toLong(), groups), "Could not load preset.")
        return EditSelection(Edit.fromNative(values), AdjustmentGroup.entries.filter { (it.bit and groups[0]) != 0 }.toSet())
    }

    fun save(name: String, selection: EditSelection) {
        val target = path(name)
        Files.createDirectories(directory)
        write(target, selection)
    }

    fun update(name: String, edit: Edit) {
        val target = path(name)
        check(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { "The preset no longer exists." }
        val original = load(name)
        val staging = Files.createTempDirectory(directory, ".update-preset-")
        val temporary = staging.resolve(target.fileName)
        try {
            write(temporary, original.copy(edit = edit))
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
            Files.deleteIfExists(staging)
        }
    }

    fun remove(name: String) {
        val target = path(name)
        check(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) { "The preset no longer exists." }
        Files.delete(target)
    }

    private fun path(name: String): Path {
        require(validName(name))
        return directory.resolve(name.trim() + SUFFIX)
    }

    private fun write(path: Path, selection: EditSelection) {
        val values = selection.applyTo(Edit(), raw = true).native()
        val groups = selection.groups.sumOf { it.bit }
        checkNative(nativeImages.preset_save(path.toString(), values, Edit.NATIVE_LENGTH.toLong(), groups), "Could not save preset.")
    }
}

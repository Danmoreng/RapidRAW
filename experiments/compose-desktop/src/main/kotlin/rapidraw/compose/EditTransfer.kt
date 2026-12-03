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

// These positions are persisted in native preset version 10.
internal enum class AdjustmentTool(val group: AdjustmentGroup, val label: String, val blends: Boolean = true) {
    Tone(AdjustmentGroup.Light, "Tone"),
    Profile(AdjustmentGroup.Light, "RAW profile", blends = false),
    WhiteBalance(AdjustmentGroup.Color, "White balance"),
    ColorIntensity(AdjustmentGroup.Color, "Vibrance and saturation"),
    Curves(AdjustmentGroup.Color, "Curves", blends = false),
    Mixer(AdjustmentGroup.Color, "Color mixer"),
    Grading(AdjustmentGroup.Color, "Color grading"),
    Monochrome(AdjustmentGroup.Color, "Black & white", blends = false),
    Lut(AdjustmentGroup.Color, "LUT", blends = false),
    Presence(AdjustmentGroup.Detail, "Clarity, structure and dehaze"),
    Sharpening(AdjustmentGroup.Detail, "Sharpening"),
    Noise(AdjustmentGroup.Detail, "Luma and color noise"),
    Bm3d(AdjustmentGroup.Detail, "Model denoising"),
    Crop(AdjustmentGroup.Geometry, "Crop, straighten and rotation", blends = false),
    Perspective(AdjustmentGroup.Geometry, "Guided perspective", blends = false),
    LensCorrection(AdjustmentGroup.Lens, "Lens profile corrections", blends = false),
    ChromaticAberration(AdjustmentGroup.Lens, "Chromatic aberration"),
    Defringe(AdjustmentGroup.Lens, "Defringe");

    val bit: Int get() = 1 shl ordinal

    companion object {
        fun inGroups(groups: Set<AdjustmentGroup>): Set<AdjustmentTool> =
            entries.filterTo(linkedSetOf()) { it.group in groups }
    }
}

internal data class EditSelection(
    val edit: Edit,
    val groups: Set<AdjustmentGroup>,
    val tools: Set<AdjustmentTool>? = null,
    val amount: Float = 1f,
) {
    val selectedTools: Set<AdjustmentTool> get() {
        val eligible = AdjustmentTool.inGroups(groups)
        return tools?.intersect(eligible) ?: eligible
    }

    val appliesGeometry: Boolean get() = amount == 1f && selectedTools.any { it.group == AdjustmentGroup.Geometry }

    fun applyTo(target: Edit, raw: Boolean): Edit {
        if (amount <= 0f) return target
        val full = amount >= 1f
        fun blend(before: Float, after: Float): Float = if (full) after else before + (after - before) * amount
        fun blendHue(before: Float, after: Float): Float {
            val distance = (after - before + 180f).mod(360f) - 180f
            return if (full) after else (before + distance * amount).mod(360f)
        }

        return selectedTools.fold(target) { result, tool ->
            when (tool) {
                AdjustmentTool.Tone -> result.copy(
                    exposure = blend(result.exposure, edit.exposure),
                    contrast = blend(result.contrast, edit.contrast),
                    highlights = blend(result.highlights, edit.highlights),
                    shadows = blend(result.shadows, edit.shadows),
                    blacks = blend(result.blacks, edit.blacks),
                    whites = blend(result.whites, edit.whites),
                    brightness = blend(result.brightness, edit.brightness),
                )
                AdjustmentTool.Profile -> if (raw && full) result.copy(rawProfile = edit.rawProfile) else result
                AdjustmentTool.WhiteBalance -> result.copy(temperature = blend(result.temperature, edit.temperature),
                    tint = blend(result.tint, edit.tint))
                AdjustmentTool.ColorIntensity -> result.copy(saturation = blend(result.saturation, edit.saturation),
                    vibrance = blend(result.vibrance, edit.vibrance))
                AdjustmentTool.Curves -> if (full) result.copy(curves = edit.curves) else result
                AdjustmentTool.Mixer -> result.copy(mixer = result.mixer.zip(edit.mixer) { before, after ->
                    MixerAdjustment(blend(before.hue, after.hue), blend(before.saturation, after.saturation),
                        blend(before.luminance, after.luminance))
                })
                AdjustmentTool.Grading -> result.copy(grading = ColorGrading(
                    wheels = result.grading.wheels.zip(edit.grading.wheels) { before, after ->
                        GradeWheel(blendHue(before.hue, after.hue), blend(before.saturation, after.saturation),
                            blend(before.luminance, after.luminance))
                    },
                    blending = blend(result.grading.blending, edit.grading.blending),
                    balance = blend(result.grading.balance, edit.grading.balance),
                ))
                AdjustmentTool.Monochrome -> if (full) result.copy(monochrome = edit.monochrome) else result
                AdjustmentTool.Lut -> if (full) result.copy(lut = edit.lut) else result
                AdjustmentTool.Presence -> result.copy(clarity = blend(result.clarity, edit.clarity),
                    structure = blend(result.structure, edit.structure), dehaze = blend(result.dehaze, edit.dehaze))
                AdjustmentTool.Sharpening -> result.copy(sharpening = blend(result.sharpening, edit.sharpening),
                    sharpeningThreshold = blend(result.sharpeningThreshold, edit.sharpeningThreshold))
                AdjustmentTool.Noise -> result.copy(lumaNoiseReduction = blend(result.lumaNoiseReduction, edit.lumaNoiseReduction),
                    colorNoiseReduction = blend(result.colorNoiseReduction, edit.colorNoiseReduction))
                AdjustmentTool.Bm3d -> when {
                    full -> result.copy(bm3d = edit.bm3d)
                    edit.bm3d.enabled && result.bm3d.method != edit.bm3d.method -> result
                    else -> result.copy(bm3d = result.bm3d.copy(strength = blend(result.bm3d.strength, edit.bm3d.strength)))
                }
                AdjustmentTool.Crop -> if (full) result.copy(crop = edit.crop, cropAspect = edit.cropAspect,
                    angle = edit.angle, quarterTurns = edit.quarterTurns) else result
                AdjustmentTool.Perspective -> if (full) result.copy(perspective = edit.perspective) else result
                AdjustmentTool.LensCorrection -> if (raw && full) result.copy(
                    lensCorrections = edit.lensCorrections,
                    lensDistortionAdjustment = edit.lensDistortionAdjustment,
                    lensVignettingAdjustment = edit.lensVignettingAdjustment,
                ) else result
                AdjustmentTool.ChromaticAberration -> result.copy(
                    chromaticAberrationRedCyan = blend(result.chromaticAberrationRedCyan, edit.chromaticAberrationRedCyan),
                    chromaticAberrationBlueYellow = blend(result.chromaticAberrationBlueYellow, edit.chromaticAberrationBlueYellow),
                )
                AdjustmentTool.Defringe -> result.copy(defringePurple = blend(result.defringePurple, edit.defringePurple),
                    defringeGreen = blend(result.defringeGreen, edit.defringeGreen))
            }
        }
    }
}

internal object Presets {
    const val SUFFIX = ".rrpreset.json"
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

    fun load(name: String): EditSelection = read(path(name))

    fun save(name: String, selection: EditSelection) {
        val target = path(name)
        Files.createDirectories(directory)
        write(target, selection)
    }

    fun importFile(source: Path): String {
        require(source.name.endsWith(SUFFIX, ignoreCase = true)) { "Choose a .rrpreset.json file." }
        val name = source.name.dropLast(SUFFIX.length)
        save(name, read(source))
        return name
    }

    fun exportFile(name: String, target: Path) {
        require(target.name.endsWith(SUFFIX, ignoreCase = true)) { "Use a .rrpreset.json filename." }
        write(target, load(name))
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

    private fun read(path: Path): EditSelection {
        val values = FloatArray(Edit.NATIVE_LENGTH)
        val scope = IntArray(2)
        checkNative(nativeImages.preset_load_v2(path.toString(), values, Edit.NATIVE_LENGTH.toLong(), scope),
            "Could not load preset.")
        val groups = AdjustmentGroup.entries.filterTo(linkedSetOf()) { it.bit and scope[0] != 0 }
        val tools = scope[1].takeIf { it != 0 }?.let { mask ->
            AdjustmentTool.entries.filterTo(linkedSetOf()) { it.bit and mask != 0 }
        }
        return EditSelection(Edit.fromNative(values), groups, tools)
    }

    private fun write(path: Path, selection: EditSelection) {
        val tools = selection.selectedTools
        val groups = tools.mapTo(linkedSetOf(), AdjustmentTool::group)
        require(groups.isNotEmpty()) { "Select at least one adjustment tool." }
        val mask = if (tools == AdjustmentTool.inGroups(groups)) 0 else tools.sumOf(AdjustmentTool::bit)
        val values = selection.copy(amount = 1f).applyTo(Edit(), raw = true).native()
        checkNative(nativeImages.preset_save_v2(path.toString(), values, Edit.NATIVE_LENGTH.toLong(), groups.sumOf(AdjustmentGroup::bit), mask),
            "Could not save preset.")
    }
}

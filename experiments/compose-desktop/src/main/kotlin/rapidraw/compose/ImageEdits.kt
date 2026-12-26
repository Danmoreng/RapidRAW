package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray

internal data class Crop(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun unrotated(turns: Int): Crop = when (turns) {
        1 -> Crop(top, 1f - right, bottom, 1f - left)
        2 -> Crop(1f - right, 1f - bottom, 1f - left, 1f - top)
        3 -> Crop(1f - bottom, left, 1f - top, right)
        else -> this
    }

    fun oriented(turns: Int): Crop = unrotated((-turns).mod(4))
}

internal data class CropDraft(val crop: Crop, val angle: Float, val turns: Int, val aspect: CropAspect,
    val perspective: List<PerspectiveGuide>) {
    fun applyTo(edit: Edit): Edit = edit.copy(crop = crop, angle = angle, quarterTurns = turns, cropAspect = aspect,
        perspective = perspective)
}

internal enum class RawProfile(
    val code: Float, val label: String, val canon: Boolean = false, val matchedFrom: RawProfile? = null,
) {
    Basic(0f, "RapidRAW Basic"),
    AgX(1f, "RapidRAW AgX"),
    CanonStandard(2f, "Canon Standard", canon = true),
    CanonNeutral(3f, "Canon Neutral", canon = true),
    CameraBasic(4f, "Match Camera · Basic", matchedFrom = Basic),
    CameraAgX(5f, "Match Camera · AgX", matchedFrom = AgX);

    fun withCameraMatch(enabled: Boolean): RawProfile {
        val base = matchedFrom ?: this
        return if (enabled) entries.firstOrNull { it.matchedFrom == base } ?: base else base
    }
}

internal data class CurvePoint(val x: Float, val y: Float)

internal enum class CurveChannel(val label: String) {
    Master("RGB"), Red("Red"), Green("Green"), Blue("Blue");

    companion object {
        const val MAX_POINTS = 12
        val identity = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
    }
}

internal enum class MixerColor(val previewHue: Float) {
    // The preview colors use the center angles from hue_ranges.wgsl.
    Red(358f), Orange(25f), Yellow(60f), Green(115f), Aqua(180f), Blue(225f), Purple(280f), Magenta(330f);
}

internal data class MixerAdjustment(val hue: Float = 0f, val saturation: Float = 0f, val luminance: Float = 0f)

internal enum class GradeRange {
    Shadows, Midtones, Highlights, Global;
}

internal data class GradeWheel(val hue: Float = 0f, val saturation: Float = 0f, val luminance: Float = 0f)

internal const val defaultGradingBlending = 50f
internal const val defaultSharpeningThreshold = 15f

internal data class ColorGrading(
    val wheels: List<GradeWheel> = List(GradeRange.entries.size) { GradeWheel() },
    val blending: Float = defaultGradingBlending,
    val balance: Float = 0f,
) {
    operator fun get(range: GradeRange): GradeWheel = wheels[range.ordinal]

    fun withWheel(range: GradeRange, wheel: GradeWheel): ColorGrading =
        copy(wheels = wheels.mapIndexed { index, value -> if (index == range.ordinal) wheel else value })
}

internal data class Edit(
    val exposure: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val angle: Float = 0f,
    val crop: Crop = Crop(),
    val rawProfile: RawProfile = RawProfile.Basic,
    val blacks: Float = 0f,
    val saturation: Float = 0f,
    val sharpening: Float = 0f,
    val lumaNoiseReduction: Float = 0f,
    val quarterTurns: Int = 0,
    val lensCorrections: Int = 0,
    val curves: List<List<CurvePoint>> = List(CurveChannel.entries.size) { emptyList() },
    val mixer: List<MixerAdjustment> = List(MixerColor.entries.size) { MixerAdjustment() },
    val cropAspect: CropAspect = CropAspect.Free,
    val perspective: List<PerspectiveGuide> = emptyList(),
    val whites: Float = 0f,
    val brightness: Float = 0f,
    val vibrance: Float = 0f,
    val clarity: Float = 0f,
    val structure: Float = 0f,
    val dehaze: Float = 0f,
    val colorNoiseReduction: Float = 0f,
    val sharpeningThreshold: Float = defaultSharpeningThreshold,
    val grading: ColorGrading = ColorGrading(),
    val monochrome: Monochrome = Monochrome(),
    val lut: ColorLut = ColorLut(),
    val chromaticAberrationRedCyan: Float = 0f,
    val chromaticAberrationBlueYellow: Float = 0f,
    val defringePurple: Float = 0f,
    val defringeGreen: Float = 0f,
    val bm3d: Bm3dSettings = Bm3dSettings(),
    val lensDistortionAdjustment: Float = 0f,
    val lensVignettingAdjustment: Float = 0f,
) {
    val turnsSideways: Boolean get() = quarterTurns % 2 == 1

    fun withCurve(channel: CurveChannel, points: List<CurvePoint>): Edit = copy(
        curves = curves.mapIndexed { index, before ->
            if (index == channel.ordinal) points.takeUnless { it.all { p -> p.x == p.y } }.orEmpty() else before
        },
    )

    fun withMixer(color: MixerColor, value: MixerAdjustment): Edit =
        copy(mixer = mixer.mapIndexed { index, before -> if (index == color.ordinal) value else before })

    fun resetSection(section: ToolSection): Edit = when (section) {
        ToolSection.Monochrome -> copy(monochrome = Monochrome(enabled = monochrome.enabled,
            mix = monochrome.mix, toning = monochrome.toning))
        ToolSection.Curves -> copy(curves = List(CurveChannel.entries.size) { emptyList() })
        ToolSection.Mixer -> if (monochrome.enabled) {
            copy(monochrome = monochrome.copy(mix = Monochrome().mix))
        } else {
            copy(mixer = List(MixerColor.entries.size) { MixerAdjustment() })
        }
        ToolSection.Grading -> if (monochrome.enabled) {
            copy(monochrome = monochrome.copy(toning = MonochromeToning()))
        } else {
            copy(grading = ColorGrading())
        }
        ToolSection.Lut -> copy(lut = ColorLut())
        ToolSection.Bm3d -> copy(bm3d = Bm3dSettings())
        ToolSection.Lens -> copy(lensCorrections = 0, lensDistortionAdjustment = 0f, lensVignettingAdjustment = 0f)
        ToolSection.ChromaticAberration -> copy(chromaticAberrationRedCyan = 0f, chromaticAberrationBlueYellow = 0f)
        ToolSection.Defringe -> copy(defringePurple = 0f, defringeGreen = 0f)
        ToolSection.Masks -> this
    }

    fun native(): FloatArray {
        val values = FloatArray(NATIVE_LENGTH)
        floatArrayOf(
            exposure, temperature, tint, contrast, highlights, shadows, angle,
            crop.left, crop.top, crop.right, crop.bottom, rawProfile.code, blacks, saturation,
            sharpening, lumaNoiseReduction, quarterTurns.toFloat(), lensCorrections.toFloat(),
        ).copyInto(values)
        curves.forEachIndexed { channel, points ->
            val start = BASE_LENGTH + channel * CURVE_LENGTH
            values[start] = points.size.toFloat()
            points.forEachIndexed { n, point ->
                values[start + 1 + n * 2] = point.x
                values[start + 2 + n * 2] = point.y
            }
        }
        mixer.forEachIndexed { index, color ->
            val start = MIXER_OFFSET + index * 3
            values[start] = color.hue
            values[start + 1] = color.saturation
            values[start + 2] = color.luminance
        }
        values[CROP_ASPECT_INDEX] = cropAspect.code
        floatArrayOf(whites, brightness, vibrance, clarity, structure, dehaze).copyInto(values, GLOBAL_OFFSET)
        values[DETAIL_OFFSET] = colorNoiseReduction
        values[DETAIL_OFFSET + 1] = sharpeningThreshold
        perspective.guideWire().copyInto(values, PERSPECTIVE_OFFSET)
        grading.wheels.forEachIndexed { index, wheel ->
            val start = GRADING_OFFSET + index * 3
            values[start] = wheel.hue
            values[start + 1] = wheel.saturation
            values[start + 2] = wheel.luminance
        }
        values[GRADING_CONTROLS] = grading.blending
        values[GRADING_CONTROLS + 1] = grading.balance
        monochrome.writeNative(values, MONOCHROME_OFFSET)
        lut.writeNative(values, LUT_OFFSET)
        values[CHROMATIC_ABERRATION_OFFSET] = chromaticAberrationRedCyan
        values[CHROMATIC_ABERRATION_OFFSET + 1] = chromaticAberrationBlueYellow
        values[DEFRINGE_OFFSET] = defringePurple
        values[DEFRINGE_OFFSET + 1] = defringeGreen
        values[BM3D_OFFSET] = if (bm3d.enabled) bm3d.method.wireCode.toFloat() else 0f
        values[BM3D_OFFSET + 1] = bm3d.strength
        values[LENS_ADJUSTMENT_OFFSET] = lensDistortionAdjustment
        values[LENS_ADJUSTMENT_OFFSET + 1] = lensVignettingAdjustment
        return values
    }

    companion object {
        private const val BASE_LENGTH = 18
        private const val CURVE_LENGTH = 1 + CurveChannel.MAX_POINTS * 2
        private const val MIXER_OFFSET = BASE_LENGTH + 4 * CURVE_LENGTH
        private const val CROP_ASPECT_INDEX = MIXER_OFFSET + 8 * 3
        private const val GLOBAL_OFFSET = CROP_ASPECT_INDEX + 1
        private const val DETAIL_OFFSET = GLOBAL_OFFSET + 6
        private const val PERSPECTIVE_OFFSET = DETAIL_OFFSET + 2
        private const val GRADING_OFFSET = PERSPECTIVE_OFFSET + perspectiveGuideWords
        private const val GRADING_CONTROLS = GRADING_OFFSET + 12
        private const val MONOCHROME_OFFSET = GRADING_CONTROLS + 2
        private const val LUT_OFFSET = MONOCHROME_OFFSET + monochromeWords
        private const val CHROMATIC_ABERRATION_OFFSET = LUT_OFFSET + lutWords
        private const val DEFRINGE_OFFSET = CHROMATIC_ABERRATION_OFFSET + 2
        private const val BM3D_OFFSET = DEFRINGE_OFFSET + 2
        private const val LENS_ADJUSTMENT_OFFSET = BM3D_OFFSET + 2
        const val NATIVE_LENGTH = LENS_ADJUSTMENT_OFFSET + 2

        fun fromNative(v: FloatArray): Edit = Edit(
            v[0], v[1], v[2], v[3], v[4], v[5], v[6], Crop(v[7], v[8], v[9], v[10]),
            rawProfile = RawProfile.entries.first { it.code == v[11] },
            blacks = v[12], saturation = v[13],
            sharpening = v[14], lumaNoiseReduction = v[15],
            quarterTurns = v[16].toInt(),
            lensCorrections = v[17].toInt(),
            curves = CurveChannel.entries.map { channel ->
                val start = BASE_LENGTH + channel.ordinal * CURVE_LENGTH
                List(v[start].toInt()) { n -> CurvePoint(v[start + 1 + n * 2], v[start + 2 + n * 2]) }
            },
            mixer = MixerColor.entries.map { color ->
                val start = MIXER_OFFSET + color.ordinal * 3
                MixerAdjustment(v[start], v[start + 1], v[start + 2])
            },
            cropAspect = CropAspect(v[CROP_ASPECT_INDEX]),
            perspective = perspectiveFromWire(v, PERSPECTIVE_OFFSET),
            whites = v[GLOBAL_OFFSET + 0],
            brightness = v[GLOBAL_OFFSET + 1],
            vibrance = v[GLOBAL_OFFSET + 2],
            clarity = v[GLOBAL_OFFSET + 3],
            structure = v[GLOBAL_OFFSET + 4],
            dehaze = v[GLOBAL_OFFSET + 5],
            colorNoiseReduction = v[DETAIL_OFFSET],
            sharpeningThreshold = v[DETAIL_OFFSET + 1],
            grading = ColorGrading(
                wheels = GradeRange.entries.map { range ->
                    val start = GRADING_OFFSET + range.ordinal * 3
                    GradeWheel(v[start], v[start + 1], v[start + 2])
                },
                blending = v[GRADING_CONTROLS],
                balance = v[GRADING_CONTROLS + 1],
            ),
            monochrome = readMonochrome(v, MONOCHROME_OFFSET),
            lut = readColorLut(v, LUT_OFFSET),
            chromaticAberrationRedCyan = v.getOrElse(CHROMATIC_ABERRATION_OFFSET) { 0f },
            chromaticAberrationBlueYellow = v.getOrElse(CHROMATIC_ABERRATION_OFFSET + 1) { 0f },
            defringePurple = v.getOrElse(DEFRINGE_OFFSET) { 0f },
            defringeGreen = v.getOrElse(DEFRINGE_OFFSET + 1) { 0f },
            bm3d = if (v.getOrElse(BM3D_OFFSET) { 0f } == 0f) Bm3dSettings() else
                Bm3dSettings(v[BM3D_OFFSET + 1],
                    if (v[BM3D_OFFSET] == DenoiseMethod.Nind.wireCode.toFloat()) DenoiseMethod.Nind else DenoiseMethod.Bm3d),
            lensDistortionAdjustment = v.getOrElse(LENS_ADJUSTMENT_OFFSET) { 0f },
            lensVignettingAdjustment = v.getOrElse(LENS_ADJUSTMENT_OFFSET + 1) { 0f },
        )
    }
}

internal data class Recipe(
    val edit: Edit = Edit(),
    val rating: Int = 0,
    val flag: PhotoFlag = PhotoFlag.None,
    val organization: PhotoOrganization = PhotoOrganization(),
    val healing: HealingRecipe = HealingRecipe.Empty,
    val masks: List<LocalMask> = emptyList(),
) {
    fun withoutAdjustments(): Recipe = copy(edit = Edit(rawProfile = edit.rawProfile),
        healing = HealingRecipe.Empty, masks = emptyList())
}

@JvmInline
internal value class HealingRecipe(val json: String) {
    private fun strokes(): JsonArray = runCatching { Json.parseToJsonElement(json).jsonArray }
        .getOrElse { JsonArray(emptyList()) }

    val strokeCount: Int get() = strokes().size

    fun withoutStroke(index: Int): HealingRecipe? {
        val strokes = strokes()
        if (index !in strokes.indices) return null
        return HealingRecipe(JsonArray(strokes.filterIndexed { position, _ -> position != index }).toString())
    }

    fun withStroke(stroke: String): HealingRecipe =
        if (this == Empty) HealingRecipe("[$stroke]")
        else HealingRecipe(json.dropLast(1) + "," + stroke + "]")

    companion object {
        val Empty = HealingRecipe("[]")
    }
}

internal data class EditStep(val recipe: Recipe, val label: String)

internal class EditSession(initial: SavedRecipe, private val onCommit: () -> Unit) {
    var current by mutableStateOf(initial.recipe)
        private set
    var saved by mutableStateOf(initial.recipe)
        private set
    var catalogVersion = initial.version
        private set
    var history by mutableStateOf(listOf(EditStep(initial.recipe, "Opened photo")))
        private set
    var historyIndex by mutableIntStateOf(0)
        private set
    private var gesture: Recipe? = null

    val committed: Recipe get() = history[historyIndex].recipe
    val canUndo: Boolean get() = historyIndex > 0
    val canRedo: Boolean get() = historyIndex < history.lastIndex

    fun markSaved(recipe: Recipe, version: CatalogVersion?) {
        saved = recipe
        catalogVersion = version
    }

    fun preview(edit: Edit) = previewRecipe(current.copy(edit = edit))

    fun previewRecipe(recipe: Recipe) {
        if (gesture == null) gesture = current
        current = recipe
    }

    fun finish() {
        val from = gesture ?: return
        gesture = null
        if (from != current) record(from)
    }

    fun replace(recipe: Recipe, label: String? = null) {
        finish()
        if (recipe == current) return
        val before = current
        current = recipe
        record(before, label)
    }

    private fun record(before: Recipe, label: String? = null) {
        history = (history.take(historyIndex + 1) + EditStep(current, label ?: describeChange(before, current))).takeLast(51)
        historyIndex = history.lastIndex
        onCommit()
    }

    fun undo() {
        finish()
        jump(historyIndex - 1)
    }

    fun redo() = jump(historyIndex + 1)

    fun jump(index: Int) {
        if (index !in history.indices) return
        finish()
        if (index !in history.indices || index == historyIndex) return
        historyIndex = index
        current = committed
        onCommit()
    }
}

private fun describeChange(before: Recipe, after: Recipe): String {
    val a = before.edit
    val b = after.edit
    val changes = mutableListOf<String>()
    if (before.masks != after.masks) changes += "Local adjustments"
    fun number(label: String, old: Float, new: Float, precision: Int = 0) {
        if (old != new) changes += "$label ${String.format(Locale.ROOT, "%+.${precision}f", new)}"
    }
    number("Exposure", a.exposure, b.exposure, 2)
    number("Temperature", a.temperature, b.temperature)
    number("Tint", a.tint, b.tint)
    number("Contrast", a.contrast, b.contrast)
    number("Highlights", a.highlights, b.highlights)
    number("Shadows", a.shadows, b.shadows)
    number("Whites", a.whites, b.whites)
    number("Blacks", a.blacks, b.blacks)
    number("Brightness", a.brightness, b.brightness)
    number("Saturation", a.saturation, b.saturation)
    number("Vibrance", a.vibrance, b.vibrance)
    number("Clarity", a.clarity, b.clarity)
    number("Texture", a.structure, b.structure)
    number("Dehaze", a.dehaze, b.dehaze)
    number("Sharpening", a.sharpening, b.sharpening)
    number("Sharpening threshold", a.sharpeningThreshold, b.sharpeningThreshold)
    number("Luma noise reduction", a.lumaNoiseReduction, b.lumaNoiseReduction)
    number("Color noise reduction", a.colorNoiseReduction, b.colorNoiseReduction)
    if (a.bm3d != b.bm3d) {
        changes += if (b.bm3d.enabled) "${b.bm3d.method.label} ${b.bm3d.strength.roundToInt()}%" else "Denoising off"
    }
    if (a.rawProfile != b.rawProfile) changes += b.rawProfile.label
    if (a.lensCorrections != b.lensCorrections) changes += "Lens correction"
    number("Lens distortion amount", a.lensDistortionAdjustment, b.lensDistortionAdjustment)
    number("Lens vignetting amount", a.lensVignettingAdjustment, b.lensVignettingAdjustment)
    number("Red / Cyan", a.chromaticAberrationRedCyan, b.chromaticAberrationRedCyan)
    number("Blue / Yellow", a.chromaticAberrationBlueYellow, b.chromaticAberrationBlueYellow)
    number("Purple fringing", a.defringePurple, b.defringePurple)
    number("Green fringing", a.defringeGreen, b.defringeGreen)
    for (channel in CurveChannel.entries) {
        if (a.curves[channel.ordinal] != b.curves[channel.ordinal]) changes += "Curve ${channel.label}"
    }
    for (color in MixerColor.entries) {
        if (a.mixer[color.ordinal] != b.mixer[color.ordinal]) changes += "Mixer ${color.name}"
    }
    for (range in GradeRange.entries) {
        if (a.grading[range] != b.grading[range]) changes += "Grading ${range.name.lowercase()}"
    }
    number("Grading blending", a.grading.blending, b.grading.blending)
    number("Grading balance", a.grading.balance, b.grading.balance)
    if (a.monochrome.enabled != b.monochrome.enabled) changes += if (b.monochrome.enabled) "Black & white" else "Color"
    if (a.monochrome.film != b.monochrome.film) changes += b.monochrome.film.label
    if (a.monochrome.mix != b.monochrome.mix) changes += "Black & white mixer"
    if (a.monochrome.toning != b.monochrome.toning) changes += "Toning"
    if (a.monochrome.filterHue != b.monochrome.filterHue || a.monochrome.filterStrength != b.monochrome.filterStrength) {
        changes += "Black & white filter"
    }
    if (a.lut.asset != b.lut.asset || a.lut.sceneReferred != b.lut.sceneReferred) changes += "Color LUT"
    else number("LUT intensity", a.lut.intensity, b.lut.intensity)
    if (a.crop != b.crop || a.cropAspect != b.cropAspect) changes += "Crop"
    if (a.perspective != b.perspective) changes += "Guided perspective"
    if (before.healing != after.healing) changes += "Healing brush"
    if (a.quarterTurns != b.quarterTurns) changes += "Rotate"
    number("Straighten", a.angle, b.angle, 1)
    if (before.rating != after.rating) changes += "Rating ${after.rating}★"
    if (before.flag != after.flag) changes += after.flag.label
    if (before.organization.color != after.organization.color) changes += after.organization.color.label
    if (before.organization.tags != after.organization.tags) changes += "Tags"
    return changes.take(2).joinToString(" · ").ifEmpty { "Adjustments changed" } +
        if (changes.size > 2) " (+${changes.size - 2})" else ""
}

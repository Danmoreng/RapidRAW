package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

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

internal data class CropDraft(val crop: Crop, val angle: Float, val turns: Int, val aspect: CropAspect) {
    fun applyTo(edit: Edit): Edit = edit.copy(crop = crop, angle = angle, quarterTurns = turns, cropAspect = aspect)
}

internal enum class RawProfile(val code: Float, val label: String, val canon: Boolean = false) {
    Basic(0f, "RapidRAW Basic"),
    AgX(1f, "RapidRAW AgX"),
    CanonStandard(2f, "Canon Standard", canon = true),
    CanonNeutral(3f, "Canon Neutral", canon = true),
}

internal data class CurvePoint(val x: Float, val y: Float)

internal enum class CurveChannel(val label: String) {
    Master("RGB"), Red("R"), Green("G"), Blue("B");

    companion object {
        const val MAX_POINTS = 12
        val identity = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
    }
}

internal enum class MixerColor {
    Red, Orange, Yellow, Green, Aqua, Blue, Purple, Magenta;
}

internal data class MixerAdjustment(val hue: Float = 0f, val saturation: Float = 0f, val luminance: Float = 0f)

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
    val whites: Float = 0f,
    val brightness: Float = 0f,
    val vibrance: Float = 0f,
    val clarity: Float = 0f,
    val structure: Float = 0f,
    val dehaze: Float = 0f,
) {
    val turnsSideways: Boolean get() = quarterTurns % 2 == 1

    fun withCurve(channel: CurveChannel, points: List<CurvePoint>): Edit = copy(
        curves = curves.mapIndexed { index, before ->
            if (index == channel.ordinal) points.takeUnless { it.all { p -> p.x == p.y } }.orEmpty() else before
        },
    )

    fun withMixer(color: MixerColor, value: MixerAdjustment): Edit =
        copy(mixer = mixer.mapIndexed { index, before -> if (index == color.ordinal) value else before })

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
        return values
    }

    companion object {
        private const val BASE_LENGTH = 18
        private const val CURVE_LENGTH = 1 + CurveChannel.MAX_POINTS * 2
        private const val MIXER_OFFSET = BASE_LENGTH + 4 * CURVE_LENGTH
        private const val CROP_ASPECT_INDEX = MIXER_OFFSET + 8 * 3
        private const val GLOBAL_OFFSET = CROP_ASPECT_INDEX + 1
        const val NATIVE_LENGTH = GLOBAL_OFFSET + 6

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
            whites = v[GLOBAL_OFFSET + 0],
            brightness = v[GLOBAL_OFFSET + 1],
            vibrance = v[GLOBAL_OFFSET + 2],
            clarity = v[GLOBAL_OFFSET + 3],
            structure = v[GLOBAL_OFFSET + 4],
            dehaze = v[GLOBAL_OFFSET + 5],
        )
    }
}

internal data class Recipe(val edit: Edit = Edit(), val rating: Int = 0, val flag: PhotoFlag = PhotoFlag.None)

internal class EditSession(initial: Recipe) {
    var current by mutableStateOf(initial)
        private set
    var saved by mutableStateOf(initial)
    private var undo by mutableStateOf(emptyList<Recipe>())
    private var redo by mutableStateOf(emptyList<Recipe>())
    private var gesture: Recipe? = null

    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()

    fun preview(edit: Edit) {
        if (gesture == null) gesture = current
        current = current.copy(edit = edit)
    }

    fun finish() {
        val from = gesture ?: return
        gesture = null
        if (from != current) {
            undo = (undo + from).takeLast(48)
            redo = emptyList()
        }
    }

    fun replace(recipe: Recipe) {
        finish()
        if (recipe == current) return
        undo = (undo + current).takeLast(48)
        current = recipe
        redo = emptyList()
    }

    fun undo() {
        finish()
        val previous = undo.lastOrNull() ?: return
        redo = redo + current
        current = previous
        undo = undo.dropLast(1)
    }

    fun redo() {
        val next = redo.lastOrNull() ?: return
        undo = undo + current
        current = next
        redo = redo.dropLast(1)
    }
}

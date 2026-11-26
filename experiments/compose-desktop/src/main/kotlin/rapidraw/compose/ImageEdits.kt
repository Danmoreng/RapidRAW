package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal data class Crop(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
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
    val agx: Boolean = false,
    val blacks: Float = 0f,
    val saturation: Float = 0f,
    val sharpening: Float = 0f,
    val lumaNoiseReduction: Float = 0f,
) {
    fun native(): FloatArray = floatArrayOf(
        exposure, temperature, tint, contrast, highlights, shadows, angle,
        crop.left, crop.top, crop.right, crop.bottom, if (agx) 1f else 0f, blacks, saturation,
        sharpening, lumaNoiseReduction,
    )

    companion object {
        const val NATIVE_LENGTH = 16

        fun fromNative(v: FloatArray): Edit = Edit(
            v[0], v[1], v[2], v[3], v[4], v[5], v[6], Crop(v[7], v[8], v[9], v[10]), agx = v[11] == 1f,
            blacks = v[12], saturation = v[13],
            sharpening = v[14], lumaNoiseReduction = v[15],
        )
    }
}

internal data class Recipe(val edit: Edit = Edit(), val rating: Int = 0)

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

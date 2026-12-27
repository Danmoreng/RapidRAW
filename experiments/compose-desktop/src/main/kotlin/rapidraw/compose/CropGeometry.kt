package rapidraw.compose

import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@JvmInline
internal value class CropAspect(val code: Float) {
    fun oriented(turns: Int): CropAspect =
        if (code > 0f && turns % 2 == 1) CropAspect(1f / code) else this

    fun normalized(imageAspect: Float): Float? = when (this) {
        Free -> null
        Original -> 1f
        else -> code / imageAspect
    }

    val label: String
        get() {
            presets.firstOrNull { (_, preset) -> abs(preset.code - code) < 0.0001f }?.let { return it.first }
            for (height in 1..40) {
                val width = (code * height).roundToInt()
                if (abs(width.toFloat() / height - code) < 0.00001f) return "$width:$height"
            }
            return String.format(Locale.ROOT, "%.3f:1", code)
        }

    companion object {
        val Free = CropAspect(0f)
        val Original = CropAspect(-1f)
        val presets = listOf(
            "Free" to Free, "Original" to Original, "1:1" to CropAspect(1f),
            "3:2" to CropAspect(3f / 2f), "2:3" to CropAspect(2f / 3f),
            "4:5" to CropAspect(4f / 5f), "5:4" to CropAspect(5f / 4f),
            "16:9" to CropAspect(16f / 9f), "9:16" to CropAspect(9f / 16f),
        )

        fun custom(width: String, height: String): CropAspect? {
            val w = width.toFloatOrNull() ?: return null
            val h = height.toFloatOrNull() ?: return null
            val ratio = w / h
            return CropAspect(ratio).takeIf { w > 0f && h > 0f && ratio in 0.05f..20f }
        }
    }
}

internal const val maximumStraightenAngle = 30f

internal data class HorizonLine(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    fun unrotated(turns: Int): HorizonLine = when (turns) {
        1 -> HorizonLine(y1, 1f - x1, y2, 1f - x2)
        2 -> HorizonLine(1f - x1, 1f - y1, 1f - x2, 1f - y2)
        3 -> HorizonLine(1f - y1, x1, 1f - y2, x2)
        else -> this
    }
}

internal enum class GuideDirection(val code: Float, val label: String) {
    Vertical(1f, "Vertical"), Horizontal(2f, "Horizontal");

    fun unrotated(turns: Int): GuideDirection = if (turns % 2 == 0) this else entries[1 - ordinal]

    fun accepts(line: HorizonLine, aspect: Float): Boolean {
        val dx = abs(line.x2 - line.x1) * aspect
        val dy = abs(line.y2 - line.y1)
        val length = kotlin.math.hypot(dx, dy)
        if (length < .02f * kotlin.math.hypot(aspect, 1f)) return false
        val slopeLimit = kotlin.math.tan(35.0 * Math.PI / 180.0).toFloat()
        return if (this == Vertical) dx <= dy * slopeLimit else dy <= dx * slopeLimit
    }
}

internal data class PerspectiveGuide(val direction: GuideDirection, val line: HorizonLine)

internal const val perspectiveGuideWords = 20

internal fun List<PerspectiveGuide>.guideWire(): FloatArray {
    val wire = FloatArray(perspectiveGuideWords)
    forEachIndexed { index, guide ->
        val line = guide.line
        floatArrayOf(guide.direction.code, line.x1, line.y1, line.x2, line.y2).copyInto(wire, index * 5)
    }
    return wire
}

internal fun perspectiveFromWire(values: FloatArray, start: Int): List<PerspectiveGuide> = buildList {
    for (i in start until start + perspectiveGuideWords step 5) {
        val direction = GuideDirection.entries.firstOrNull { it.code == values[i] } ?: continue
        add(PerspectiveGuide(direction, HorizonLine(values[i + 1], values[i + 2], values[i + 3], values[i + 4])))
    }
}

internal fun Crop.fitInside(bounds: Crop): Crop {
    val scale = min(1f, min(bounds.width / width, bounds.height / height))
    val nextWidth = width * scale
    val nextHeight = height * scale
    val x = ((left + right - nextWidth) * 0.5f).coerceIn(bounds.left, max(bounds.left, bounds.right - nextWidth))
    val y = ((top + bottom - nextHeight) * 0.5f).coerceIn(bounds.top, max(bounds.top, bounds.bottom - nextHeight))
    return Crop(x, y, x + nextWidth, y + nextHeight)
}

internal fun Crop.withAspect(ratio: Float): Crop {
    val maxHeight = min(1f, 1f / ratio)
    val minHeight = max(0.012f, 0.012f / ratio).coerceAtMost(maxHeight)
    val newHeight = sqrt(width * height / ratio).coerceIn(minHeight, maxHeight)
    val newWidth = newHeight * ratio
    val x = ((left + right - newWidth) / 2f).coerceIn(0f, max(0f, 1f - newWidth))
    val y = ((top + bottom - newHeight) / 2f).coerceIn(0f, max(0f, 1f - newHeight))
    return Crop(x, y, min(1f, x + newWidth), min(1f, y + newHeight))
}

private fun Crop.originalDragRatio(imageAspect: Float, movedWidth: Float, movedHeight: Float): Float {
    val flipped = 1f / (imageAspect * imageAspect)
    if (imageAspect == 1f || flipped !in 0.012f..(1f / 0.012f)) return 1f
    val w = max(0f, movedWidth) * imageAspect
    val h = max(0f, movedHeight)
    val threshold = min(1.05f, (1f + max(imageAspect, 1f / imageAspect)) / 2f)
    val landscape = when {
        w > h * threshold -> true
        h > w * threshold -> false
        else -> width * imageAspect > height
    }
    return if (landscape == (imageAspect > 1f)) 1f else flipped
}

internal fun Crop.resizeLocked(
    aspect: CropAspect, imageAspect: Float, current: Crop, x: Int, y: Int, dx: Float, dy: Float,
): Crop {
    val movedWidth = width + dx * x
    val movedHeight = height + dy * y
    val ratio = if (aspect == CropAspect.Original) current.originalDragRatio(imageAspect, movedWidth, movedHeight)
        else checkNotNull(aspect.normalized(imageAspect))
    val anchorX = if (x < 0) right else if (x > 0) left else (left + right) / 2f
    val anchorY = if (y < 0) bottom else if (y > 0) top else (top + bottom) / 2f
    fun available(anchor: Float, side: Int): Float = when {
        side < 0 -> anchor
        side > 0 -> 1f - anchor
        else -> 2f * min(anchor, 1f - anchor)
    }
    val maxHeight = min(available(anchorX, x) / ratio, available(anchorY, y))
    val minHeight = max(0.012f, 0.012f / ratio).coerceAtMost(maxHeight)
    val requested = when {
        x == 0 -> movedHeight
        y == 0 -> movedWidth / ratio
        else -> (movedWidth * ratio + movedHeight) / (ratio * ratio + 1f)
    }
    val nextHeight = requested.coerceIn(minHeight, maxHeight)
    val nextWidth = ratio * nextHeight
    val nextLeft = anchorX - when {
        x < 0 -> nextWidth
        x == 0 -> nextWidth / 2f
        else -> 0f
    }
    val nextTop = anchorY - when {
        y < 0 -> nextHeight
        y == 0 -> nextHeight / 2f
        else -> 0f
    }
    return Crop(max(0f, nextLeft), max(0f, nextTop), min(1f, nextLeft + nextWidth), min(1f, nextTop + nextHeight))
}

internal fun Crop.insideStraightenedPhoto(degrees: Float, imageAspect: Float): Crop {
    if (degrees == 0f) return this
    val angle = Math.toRadians(degrees.toDouble()).toFloat()
    val c = cos(angle)
    val s = sin(angle)
    var scale = 1f
    for (x in listOf(left - 0.5f, right - 0.5f)) {
        for (y in listOf(top - 0.5f, bottom - 0.5f)) {
            val sourceX = c * x + s * y / imageAspect
            val sourceY = -s * x * imageAspect + c * y
            scale = max(scale, 2f * max(abs(sourceX), abs(sourceY)))
        }
    }
    if (scale == 1f || min(width, height) / scale < 0.01f) return this
    return Crop(0.5f + (left - 0.5f) / scale, 0.5f + (top - 0.5f) / scale,
        0.5f + (right - 0.5f) / scale, 0.5f + (bottom - 0.5f) / scale)
}

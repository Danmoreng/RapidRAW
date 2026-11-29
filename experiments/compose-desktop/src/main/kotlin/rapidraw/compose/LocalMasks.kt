package rapidraw.compose

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val maximumLocalMasks = 8
internal const val maximumMaskPoints = 512
internal const val maximumMaskStrokes = 128
internal const val maximumLocalMaskPoints = 8192
internal const val maximumMaskRefinements = 24

internal enum class MaskKind(val wire: String, val label: String) {
    Brush("brush", "Brush"),
    Linear("linear", "Linear gradient"),
    Radial("radial", "Radial gradient"),
    Subject("subject", "Subject"),
    Foreground("foreground", "Foreground"),
    Sky("sky", "Sky"),
    Color("color", "Color range"),
    Luminance("luminance", "Luminance range");

    val automatic: Boolean get() = this == Subject || this == Foreground || this == Sky
    val range: Boolean get() = this == Color || this == Luminance
    val dragGuide: Boolean get() = this == Linear || this == Radial || this == Subject
}

internal enum class MaskCombine(val wire: String, val label: String) {
    Add("add", "Add"), Subtract("subtract", "Subtract"), Intersect("intersect", "Intersect"),
}

internal data class MaskPoint(val x: Float, val y: Float) {
    fun wire() = JsonArray(listOf(JsonPrimitive(x), JsonPrimitive(y)))

    companion object {
        fun read(value: JsonElement): MaskPoint =
            value.jsonArray.let { MaskPoint(it[0].jsonPrimitive.float, it[1].jsonPrimitive.float) }
    }
}

internal data class MaskStroke(val points: List<MaskPoint>, val radius: Float, val feather: Float, val erase: Boolean) {
    fun wire() = buildJsonObject {
        put("points", JsonArray(points.map(MaskPoint::wire)))
        put("radius", radius)
        put("feather", feather)
        put("erase", erase)
    }

    companion object {
        fun read(value: JsonObject) = MaskStroke(value.getValue("points").jsonArray.map(MaskPoint::read),
            value.number("radius"), value.number("feather"), value.getValue("erase").jsonPrimitive.boolean)
    }
}

internal data class MaskRefinement(val operation: MaskCombine, val stroke: MaskStroke) {
    fun wire() = buildJsonObject {
        put("operation", operation.wire)
        put("stroke", stroke.wire())
    }

    companion object {
        fun read(value: JsonObject) = MaskRefinement(
            MaskCombine.entries.first { it.wire == value.getValue("operation").jsonPrimitive.content },
            MaskStroke.read(value.getValue("stroke").jsonObject),
        )
    }
}

internal sealed interface MaskShape {
    val kind: MaskKind?
    fun wire(): JsonObject

    data object Whole : MaskShape {
        override val kind: MaskKind? = null
        override fun wire() = buildJsonObject { put("kind", "whole") }
    }

    data class Brush(val strokes: List<MaskStroke>) : MaskShape {
        override val kind = MaskKind.Brush
        override fun wire() = buildJsonObject {
            put("kind", kind.wire)
            put("strokes", JsonArray(strokes.map(MaskStroke::wire)))
        }
    }

    data class Gradient(
        override val kind: MaskKind, val start: MaskPoint, val end: MaskPoint, val feather: Float = defaultRadialFeather,
    ) : MaskShape {
        override fun wire() = buildJsonObject {
            put("kind", kind.wire)
            put("start", start.wire())
            put("end", end.wire())
            if (kind == MaskKind.Radial) put("feather", feather)
        }
    }

    data class Automatic(override val kind: MaskKind, val bitmap: String) : MaskShape {
        override fun wire() = buildJsonObject {
            put("kind", "automatic")
            put("method", kind.wire)
            put("bitmap", bitmap)
        }
    }

    companion object {
        fun read(value: JsonObject): MaskShape {
            val wire = value.getValue("kind").jsonPrimitive.content
            if (wire == "whole") return Whole
            if (wire == "automatic") {
                val method = value.getValue("method").jsonPrimitive.content
                return Automatic(MaskKind.entries.first { it.automatic && it.wire == method },
                    value.getValue("bitmap").jsonPrimitive.content)
            }
            val kind = MaskKind.entries.first { it.wire == wire }
            if (kind == MaskKind.Brush) return Brush(value.getValue("strokes").jsonArray.map { MaskStroke.read(it.jsonObject) })
            return Gradient(kind, MaskPoint.read(value.getValue("start")), MaskPoint.read(value.getValue("end")),
                value["feather"]?.jsonPrimitive?.float ?: 0.5f)
        }
    }
}

internal const val defaultMaskRangeTolerance = 0.20f
internal const val defaultRadialFeather = 0.5f
internal const val defaultMaskOpacity = 1f

internal data class RangeSample(val point: MaskPoint, val tolerance: Float = defaultMaskRangeTolerance) {
    fun wire() = buildJsonObject {
        put("point", point.wire())
        put("tolerance", tolerance)
    }

    fun writeParameters(values: FloatArray, offset: Int) {
        values[offset] = point.x
        values[offset + 1] = point.y
        values[offset + 2] = tolerance
        values[offset + 3] = 1f
    }

    companion object {
        fun read(value: JsonObject) = RangeSample(MaskPoint.read(value.getValue("point")), value.number("tolerance"))
    }
}

internal data class MaskRanges(val color: RangeSample? = null, val luminance: RangeSample? = null) {
    val isEmpty: Boolean get() = color == null && luminance == null

    operator fun get(kind: MaskKind): RangeSample? = when (kind) {
        MaskKind.Color -> color
        MaskKind.Luminance -> luminance
        else -> error("Expected a range tool")
    }

    fun with(kind: MaskKind, sample: RangeSample?): MaskRanges = when (kind) {
        MaskKind.Color -> copy(color = sample)
        MaskKind.Luminance -> copy(luminance = sample)
        else -> error("Expected a range tool")
    }

    fun wire() = buildJsonObject {
        color?.let { put("color", it.wire()) }
        luminance?.let { put("luminance", it.wire()) }
    }

    fun writeParameters(values: FloatArray, offset: Int) {
        color?.writeParameters(values, offset)
        luminance?.writeParameters(values, offset + 4)
    }

    companion object {
        fun read(value: JsonObject?) = MaskRanges(
            value?.get("color")?.jsonObject?.let(RangeSample::read),
            value?.get("luminance")?.jsonObject?.let(RangeSample::read),
        )
    }
}

internal data class LocalMask(
    val shape: MaskShape,
    val enabled: Boolean = true,
    val inverted: Boolean = false,
    val opacity: Float = defaultMaskOpacity,
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val saturation: Float = 0f,
    val refinements: List<MaskRefinement> = emptyList(),
    val ranges: MaskRanges = MaskRanges(),
    val name: String? = null,
) {
    val label: String get() = name ?: shape.kind?.label ?: when {
        ranges.color != null && ranges.luminance != null -> "Color + luminance"
        ranges.color != null -> MaskKind.Color.label
        ranges.luminance != null -> MaskKind.Luminance.label
        else -> "Whole image"
    }
    val pointCount get() = (shape as? MaskShape.Brush)?.strokes.orEmpty().sumOf { it.points.size } +
        refinements.sumOf { it.stroke.points.size }

    fun wire() = buildJsonObject {
        put("shape", shape.wire())
        name?.let { put("name", it) }
        put("enabled", enabled)
        put("inverted", inverted)
        put("opacity", opacity)
        put("exposure", exposure)
        put("contrast", contrast)
        put("highlights", highlights)
        put("shadows", shadows)
        put("saturation", saturation)
        if (refinements.isNotEmpty()) put("refinements", JsonArray(refinements.map(MaskRefinement::wire)))
        if (!ranges.isEmpty) put("ranges", ranges.wire())
    }

    fun sharesGeometry(other: LocalMask) = shape == other.shape && refinements == other.refinements

    fun writeParameters(values: FloatArray, offset: Int) {
        values[offset] = if (enabled) 1f else 0f
        values[offset + 1] = if (inverted) 1f else 0f
        values[offset + 2] = opacity
        values[offset + 3] = exposure
        values[offset + 4] = contrast
        values[offset + 5] = highlights
        values[offset + 6] = shadows
        values[offset + 7] = saturation
    }

    companion object {
        fun read(value: JsonObject) = LocalMask(
            MaskShape.read(value.getValue("shape").jsonObject),
            value.getValue("enabled").jsonPrimitive.boolean,
            value.getValue("inverted").jsonPrimitive.boolean,
            value.number("opacity"), value.number("exposure"), value.number("contrast"),
            value.number("highlights"), value.number("shadows"), value.number("saturation"),
            value["refinements"]?.jsonArray?.map { MaskRefinement.read(it.jsonObject) }.orEmpty(),
            MaskRanges.read(value["ranges"]?.jsonObject),
            value["name"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank),
        )
    }
}

internal fun readLocalMasks(value: JsonElement?): List<LocalMask> =
    value?.jsonArray?.map { LocalMask.read(it.jsonObject) }.orEmpty()

internal fun List<LocalMask>.wireMasks() = buildJsonArray { forEach { add(it.wire()) } }

internal fun localWork(healing: HealingRecipe, masks: List<LocalMask> = emptyList()) = buildJsonObject {
    if (healing != HealingRecipe.Empty) put("healing", Json.parseToJsonElement(healing.json))
    if (masks.isNotEmpty()) put("masks", masks.wireMasks())
}.toString()

internal fun mapMaskPoints(image: PreviewImage, displayed: Edit, points: FloatArray): List<MaskPoint> {
    val settings = displayed.native()
    val count = points.size / 2
    val transform: (com.sun.jna.Pointer?) -> Int = { frame ->
        nativeImages.local_mask_map_points(frame, image.sourceWidth, image.sourceHeight,
            settings, settings.size.toLong(), points, count.toLong())
    }
    val result = if (image is DevelopedRaw) image.withFrame(transform) ?: return emptyList() else transform(null)
    checkNative(result, "Could not map the mask gesture.")
    return (0 until count).map { MaskPoint(points[it * 2], points[it * 2 + 1]) }
        .filter { it.x in 0f..1f && it.y in 0f..1f }
}

private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.float

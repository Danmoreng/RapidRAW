package rapidraw.compose

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.awt.EventQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val rasterMode = 2

internal const val maximumBrushPoints = 4096

internal fun PreviewImage.supportsHealing(): Boolean = this is DevelopedRaw || this is PreviewPixels && mode == rasterMode

private val PreviewPixels.healingExtents get() = intArrayOf(width, height, sourceWidth, sourceHeight)

internal data class BrushSource(val name: String, val frame: DenoisedPreview)

internal data class PhotoPlacement(
    val name: String, val x: Int, val y: Int, val limitX: Int, val limitY: Int, val feather: Float,
)

private fun orientedShift(x: Int, y: Int, turns: Int) = when (turns.mod(4)) {
    1 -> -y to x
    2 -> -x to -y
    3 -> y to -x
    else -> x to y
}

internal fun HealingRecipe.placement(index: Int, turns: Int): PhotoPlacement? {
    val stroke = strokes.getOrNull(index)?.jsonObject ?: return null
    val photo = stroke["photo"]?.jsonObject ?: return null
    val size = photo.getValue("frame").jsonArray
    val limits = photo.getValue("travel").jsonArray
    val offset = stroke.getValue("offset").jsonArray
    fun shift(i: Int) = -(offset[i].jsonPrimitive.float * size[i].jsonPrimitive.int).roundToInt()
    val (x, y) = orientedShift(shift(0), shift(1), turns)
    val h = turns.mod(2)
    return PhotoPlacement(photo.getValue("name").jsonPrimitive.content, x, y,
        limits[h].jsonPrimitive.int, limits[1 - h].jsonPrimitive.int, photo.getValue("feather").jsonPrimitive.float)
}

internal fun HealingRecipe.positioned(index: Int, turns: Int, next: PhotoPlacement): HealingRecipe {
    val stroke = strokes.getOrNull(index)?.jsonObject ?: return this
    val photo = stroke["photo"]?.jsonObject ?: return this
    if (photo.getValue("name").jsonPrimitive.content != next.name) return this
    val size = photo.getValue("frame").jsonArray
    val (dx, dy) = orientedShift(-next.x, -next.y, -turns)
    val offset = JsonArray(listOf(JsonPrimitive(dx.toFloat() / size[0].jsonPrimitive.int),
        JsonPrimitive(dy.toFloat() / size[1].jsonPrimitive.int)))
    val updated = JsonObject(stroke + ("offset" to offset) +
        ("photo" to JsonObject(photo + ("feather" to JsonPrimitive(next.feather)))))
    return HealingRecipe(JsonArray(strokes.toMutableList().apply { set(index, updated) }))
}

internal fun planHealingStroke(
    image: PreviewImage, points: FloatArray, radius: Float, edit: Edit, source: BrushSource?,
): JsonObject {
    val result = PointerByReference()
    val settings = edit.native()
    val count = (points.size / 2).toLong()
    val code = if (source != null) {
        source.frame.withFrame { frame ->
            nativeImages.heal_copy_displayed(frame, source.name, points, count, radius,
                settings, settings.size.toLong(), result)
        } ?: error("The source photo is no longer available.")
    } else when (image) {
        is DevelopedRaw -> image.withFrame { frame ->
            nativeImages.heal_plan_displayed(frame, null, 0, null, points, count, radius,
                settings, settings.size.toLong(), result)
        } ?: error("The developed photo is no longer available.")
        is PreviewPixels -> nativeImages.heal_plan_displayed(
            null, image.rgba, image.rgba.size.toLong(),
            image.healingExtents,
            points, count, radius, settings, settings.size.toLong(), result,
        )
        else -> error("The photo is unavailable for healing.")
    }
    checkNative(code, "Could not find a healing source.")
    val pointer = checkNotNull(result.value)
    try {
        return Json.parseToJsonElement(pointer.getString(0, "UTF-8")).jsonObject
    } finally {
        nativeImages.heal_free_plan(pointer)
    }
}

internal class HealingPatch private constructor(private val pointer: Pointer) {
    private val refs = AtomicInteger(1)

    fun apply(preview: Pointer, index: Int): Boolean {
        // An in-flight render can finish after the event thread has retired this patch.
        while (true) {
            val count = refs.get()
            if (count == 0) return false
            if (refs.compareAndSet(count, count + 1)) break
        }
        try {
            checkNative(nativeImages.preview_apply_healing(preview, index, pointer), "Could not apply healing to the preview.")
        } finally {
            release()
        }
        return true
    }

    fun release() {
        if (refs.decrementAndGet() == 0) nativeImages.heal_release_patch(pointer)
    }

    companion object {
        fun prepare(image: PreviewImage, recipe: HealingRecipe, denoised: DenoisedPreview?): HealingPatch? {
            if (denoised != null) {
                return denoised.withFrame { frame ->
                    HealingPatch(nativeImages.heal_prepare_bm3d(frame, recipe.json)
                        ?: error(nativeImages.image_error() ?: "Could not prepare the BM3D healing patch."))
                }
            }
            val pointer = when (image) {
                is DevelopedRaw -> image.withFrame { frame ->
                    nativeImages.heal_prepare_raw(frame, recipe.json)
                        ?: error(nativeImages.image_error() ?: "Could not prepare the RAW healing patch.")
                } ?: return null
                is PreviewPixels ->
                    nativeImages.heal_prepare_raster_v2(image.rgba, image.rgba.size.toLong(), image.healingExtents, recipe.json)
                else -> return null
            }
            return HealingPatch(pointer ?: error(nativeImages.image_error() ?: "Could not prepare the raster healing patch."))
        }
    }
}

// Called on the event thread. The render worker borrows a lease on any patch it uploads.
internal class HealingPreview(
    private val worker: CoroutineScope,
    private val invalidate: () -> Unit,
    private val onFailure: (String) -> Unit,
) {
    private var image: PreviewImage? = null
    private var denoised: DenoisedPreview? = null
    private var photo: PhotoId? = null
    private var recipe = HealingRecipe.Empty
    private var generation = 0L
    private var job: Job? = null
    var patch: HealingPatch? = null
        private set

    fun update(source: PreviewImage?, id: PhotoId?, value: HealingRecipe, denoised: DenoisedPreview? = null) {
        val target = source?.takeIf { it.supportsHealing() && value != HealingRecipe.Empty }
        val recipe = if (target == null) HealingRecipe.Empty else value
        val filtered = denoised.takeIf { target != null }
        if (target === image && filtered === this.denoised && id == photo && recipe == this.recipe) return
        val request = ++generation
        job?.cancel()
        job = null
        if (target !== image || filtered !== this.denoised || target == null || id != photo) {
            patch?.release()
            patch = null
        }
        image = target
        this.denoised = filtered
        photo = id
        this.recipe = recipe
        if (target == null) return
        job = worker.launch {
            val prepared = runCatching { HealingPatch.prepare(target, recipe, filtered) }
            EventQueue.invokeLater {
                if (request != generation) {
                    prepared.getOrNull()?.release()
                    return@invokeLater
                }
                patch?.release()
                patch = prepared.getOrNull()
                prepared.onFailure { onFailure(it.message ?: "Could not prepare the healing preview.") }
                invalidate()
            }
        }
    }
}

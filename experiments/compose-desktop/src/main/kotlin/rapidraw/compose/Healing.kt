package rapidraw.compose

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.awt.EventQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val rasterMode = 2

internal const val maximumBrushPoints = 4096

internal fun PreviewImage.supportsHealing(): Boolean = this is DevelopedRaw || this is PreviewPixels && mode == rasterMode

internal fun planHealingStroke(image: PreviewImage, points: FloatArray, radius: Float, edit: Edit): String {
    val result = PointerByReference()
    val settings = edit.native()
    val count = (points.size / 2).toLong()
    val code = when (image) {
        is DevelopedRaw -> image.withFrame { frame ->
            nativeImages.heal_plan_displayed(frame, null, 0, null, points, count, radius,
                settings, settings.size.toLong(), result)
        } ?: error("The developed photo is no longer available.")
        is PreviewPixels -> nativeImages.heal_plan_displayed(
            null, image.rgba, image.rgba.size.toLong(),
            intArrayOf(image.width, image.height, image.sourceWidth, image.sourceHeight),
            points, count, radius, settings, settings.size.toLong(), result,
        )
        else -> error("The photo is unavailable for healing.")
    }
    checkNative(code, "Could not find a healing source.")
    val pointer = checkNotNull(result.value)
    try {
        return pointer.getString(0, "UTF-8")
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
                    nativeImages.heal_prepare_raster(image.rgba, image.rgba.size.toLong(), image.width, image.height, recipe.json)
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

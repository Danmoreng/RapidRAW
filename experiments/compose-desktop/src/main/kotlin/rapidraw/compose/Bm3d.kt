package rapidraw.compose

import com.sun.jna.Pointer
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

internal const val defaultBm3dStrength = 15f

internal enum class DenoiseMethod(val label: String, val wireCode: Int, val defaultStrength: Float) {
    Bm3d("BM3D", 1, defaultBm3dStrength),
    Nind("NIND", 3, 100f),
}

internal data class Bm3dSettings(val strength: Float = 0f, val method: DenoiseMethod = DenoiseMethod.Bm3d) {
    val enabled: Boolean get() = strength > 0f
}

internal class Bm3dRequest {
    private var handle: Pointer? = null
    @Volatile var cancelled = false
        private set

    @Synchronized
    fun cancel() {
        cancelled = true
        handle?.let(nativeImages::bm3d_request_cancel)
    }

    @Synchronized
    fun progress(): Pair<Float, Boolean> = handle?.let {
        val cpuFallback = nativeImages.bm3d_request_cpu_fallback(it) != 0
        nativeImages.bm3d_request_progress(it) / 1000f to cpuFallback
    } ?: (0f to false)

    fun compute(path: Path, settings: Bm3dSettings, previewLimit: Int, mode: ProcessingMode, lensCa: Boolean) =
        prepare(mode) { request, preferGpu ->
            nativeImages.denoise_preview_v3(path.toString(), settings.method.wireCode, settings.strength,
                previewLimit, preferGpu, request, if (lensCa) 1 else 0)
                ?: error(nativeImages.image_error()?.takeIf { it.isNotBlank() } ?: "Could not denoise the photo.")
        }

    fun copySource(path: Path, target: PreviewImage, edit: Edit, previewLimit: Int, mode: ProcessingMode) =
        prepare(mode) { request, preferGpu ->
            val settings = edit.native()
            fun load(raw: Pointer?) = nativeImages.heal_load_photo(path.toString(), raw,
                target.sourceWidth, target.sourceHeight, settings, settings.size.toLong(), previewLimit, preferGpu, request)
                ?: error(nativeImages.image_error() ?: "Could not load the source photo.")
            if (target is DevelopedRaw) target.withFrame(::load) ?: error("The target photo was closed.")
            else load(null)
        }

    private fun prepare(mode: ProcessingMode, load: (Pointer, Int) -> Pointer): DenoisedPreview {
        val request = synchronized(this) {
            check(!cancelled) { "BM3D cancelled." }
            nativeImages.bm3d_request_create().also { handle = it }
        }
        try {
            val preferGpu = if (mode == ProcessingMode.PreferGpu) 1 else 0
            val frame = load(request, preferGpu)
            return DenoisedPreview(frame, nativeImages.bm3d_request_cpu_fallback(request) != 0)
        } finally {
            synchronized(this) {
                handle = null
                nativeImages.bm3d_request_destroy(request)
            }
        }
    }
}

internal class DenoisedPreview(private val frame: Pointer, val cpuFallback: Boolean) {
    private val refs = AtomicInteger(1)
    val bytes = nativeImages.bm3d_frame_bytes(frame)

    fun retain(): Boolean {
        while (true) {
            val current = refs.get()
            if (current == 0) return false
            if (refs.compareAndSet(current, current + 1)) return true
        }
    }

    fun <T : Any> withFrame(use: (Pointer) -> T): T? {
        if (!retain()) return null
        try {
            return use(frame)
        } finally {
            release()
        }
    }

    fun release() {
        if (refs.decrementAndGet() == 0) nativeImages.bm3d_frame_release(frame)
    }
}

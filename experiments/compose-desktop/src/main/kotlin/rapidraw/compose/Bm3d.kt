package rapidraw.compose

import com.sun.jna.Pointer
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

internal enum class DenoiseMethod(val label: String, val code: Int) {
    Off("Off", 0),
    Bm3dCpu("BM3D CPU", 1),
    Bm3dVulkan("BM3D Vulkan", 2),
}

internal const val defaultBm3dStrength = 15f

internal data class Bm3dSettings(val method: DenoiseMethod = DenoiseMethod.Off, val strength: Float = 0f) {
    val enabled: Boolean get() = method != DenoiseMethod.Off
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
    fun progress(): Float = handle?.let { nativeImages.bm3d_request_progress(it) / 1000f } ?: 0f

    fun compute(path: Path, settings: Bm3dSettings, previewLimit: Int): DenoisedPreview {
        val request = synchronized(this) {
            check(!cancelled) { "BM3D cancelled." }
            nativeImages.bm3d_request_create().also { handle = it }
        }
        try {
            val frame = nativeImages.bm3d_preview(path.toString(), settings.method.code, settings.strength, previewLimit, request)
                ?: error(nativeImages.image_error()?.takeIf { it.isNotBlank() } ?: "Could not denoise the photo.")
            return DenoisedPreview(frame)
        } finally {
            synchronized(this) {
                handle = null
                nativeImages.bm3d_request_destroy(request)
            }
        }
    }
}

internal class DenoisedPreview(private val frame: Pointer) {
    private val refs = AtomicInteger(1)

    fun <T : Any> withFrame(use: (Pointer) -> T): T? {
        while (true) {
            val current = refs.get()
            if (current == 0) return null
            if (refs.compareAndSet(current, current + 1)) break
        }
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

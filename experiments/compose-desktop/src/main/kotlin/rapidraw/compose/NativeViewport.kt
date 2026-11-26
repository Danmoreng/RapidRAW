package rapidraw.compose

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.awt.Canvas
import java.awt.Color
import java.awt.EventQueue
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking

interface PreviewLibrary : Library {
    fun preview_create(window: NativeLong): Pointer?
    fun preview_upload(preview: Pointer, width: Int, height: Int, rgba: ByteArray, length: Int): Int
    fun preview_draw(preview: Pointer, width: Int, height: Int, exposure: Float, mode: Int, guides: Int): Int
    fun preview_destroy(preview: Pointer)
}

internal class NativeViewport(
    private val onFailure: (String) -> Unit,
    private val onClosed: () -> Unit,
) {
    private data class Frame(
        val width: Int,
        val height: Int,
        val pixels: PreviewPixels?,
        val pattern: Boolean,
        val exposure: Float,
        val guides: Boolean,
    )

    private val pending = AtomicReference<Frame?>(null)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var pixels: PreviewPixels? = null
    private var pattern = false
    private var exposure = 0f
    private var guides = false
    private var started = false
    private var workerActive = false
    private var closing = false

    val canvas: Canvas = object : Canvas() {
        override fun paint(graphics: Graphics) = publish()
        override fun update(graphics: Graphics) = publish()
    }.apply {
        background = Color(0x18, 0x19, 0x1D)
        isFocusable = false
        addHierarchyListener {
            if (isShowing) {
                start()
                publish()
            }
        }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = publish()
        })
        addPropertyChangeListener("graphicsConfiguration") { publish() }
    }

    fun update(image: PreviewPixels?, testPattern: Boolean, ev: Float, drawGuides: Boolean) {
        pixels = image
        pattern = testPattern
        exposure = ev
        guides = drawGuides
        publish()
    }

    fun close() {
        if (closing) return
        closing = true
        pending.set(null)
        wake.cancel()
        if (!workerActive) onClosed()
    }

    private fun start() {
        if (closing || started) return
        started = true
        // The editor hosts this Canvas for the lifetime of the window.
        val window = runCatching { NativeLong(Native.getComponentID(canvas)) }.getOrElse {
            onFailure("Could not obtain the X11 preview window.")
            return
        }
        workerActive = true
        thread(name = "RapidRAW viewport") {
            try {
                runViewport(window)
            } catch (_: CancellationException) {
                // A window close cancels pending frames.
            } catch (failure: Exception) {
                reportFailure(failure)
            } catch (failure: LinkageError) {
                reportFailure(failure)
            } finally {
                EventQueue.invokeLater {
                    workerActive = false
                    if (closing) onClosed()
                }
            }
        }
    }

    private fun publish() {
        if (closing || !canvas.isShowing || canvas.width <= 0 || canvas.height <= 0) return
        val transform = canvas.graphicsConfiguration.defaultTransform
        pending.set(
            Frame(
                (canvas.width * transform.scaleX).roundToInt(),
                (canvas.height * transform.scaleY).roundToInt(),
                pixels,
                pattern,
                exposure,
                guides,
            ),
        )
        wake.trySend(Unit)
    }

    private fun reportFailure(failure: Throwable) {
        EventQueue.invokeLater {
            if (!closing) onFailure(failure.message ?: "The Vulkan viewport failed.")
        }
    }

    private fun runViewport(window: NativeLong) {
        val path = System.getProperty("rapidraw.preview.library") ?: error("Native preview library is missing.")
        val library = Native.load(path, PreviewLibrary::class.java)
        val preview = library.preview_create(window) ?: error("Could not initialize the Vulkan viewport.")
        try {
            var uploaded: PreviewPixels? = null
            runBlocking {
                for (signal in wake) {
                    val request = pending.get() ?: continue
                    val image = request.pixels
                    if (image != null && image !== uploaded) {
                        check(library.preview_upload(preview, image.width, image.height, image.rgba, image.rgba.size) == 0) {
                            "Could not upload the preview image."
                        }
                        uploaded = image
                    }
                    val frame = pending.get()?.takeIf { it.pixels === image } ?: continue
                    val mode = when {
                        image != null -> 2
                        frame.pattern -> 1
                        else -> 0
                    }
                    check(
                        library.preview_draw(
                            preview, frame.width, frame.height, frame.exposure, mode, if (frame.guides) 1 else 0,
                        ) == 0,
                    ) { "Could not draw the Vulkan viewport." }
                }
            }
        } finally {
            library.preview_destroy(preview)
        }
    }
}

package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sun.jna.Native
import com.sun.jna.NativeLong
import java.awt.Canvas
import java.awt.Color
import java.awt.Cursor
import java.awt.EventQueue
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

internal data class ViewportState(
    val image: PreviewImage? = null,
    val pattern: Boolean = false,
    val edit: Edit = Edit(),
    val guides: Boolean = false,
    val clipping: Boolean = false,
    val pixelZoom: Boolean = false,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val cropping: Boolean = false,
)

internal class NativeViewport(
    private val onFailure: (String) -> Unit,
    private val onClosed: () -> Unit,
    private val onPan: (Float, Float) -> Unit,
    private val onCrop: (Crop) -> Unit,
) {
    private data class Frame(val width: Int, val height: Int, val state: ViewportState, val draft: Crop?, val queuedAt: Long)
    private data class Point(val x: Float, val y: Float)
    private data class HistogramRequest(val image: PreviewImage, val edit: Edit)

    private val pending = AtomicReference<Frame?>(null)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var state = ViewportState()
    private var anchor: Point? = null
    private var lastPan: Point? = null
    private var draft: Crop? = null
    private var started = false
    private var workerActive = false
    private var closing = false

    var histogram by mutableStateOf<PhotoHistogram?>(null)
        private set

    val canvas: Canvas = object : Canvas() {
        override fun paint(graphics: Graphics) = publish()
        override fun update(graphics: Graphics) = publish()
    }.apply {
        background = Color(photoMatteChannel, photoMatteChannel, photoMatteChannel)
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
        val pointer = object : MouseAdapter() {
            override fun mousePressed(event: MouseEvent) {
                if (event.button != MouseEvent.BUTTON1 || state.image == null) return
                if (state.cropping) anchor = imagePoint(event)
                else if (state.pixelZoom) lastPan = Point(event.x.toFloat(), event.y.toFloat())
            }

            override fun mouseDragged(event: MouseEvent) {
                anchor?.let { start ->
                    val end = imagePoint(event) ?: return
                    draft = Crop(min(start.x, end.x), min(start.y, end.y), max(start.x, end.x), max(start.y, end.y))
                    publish()
                    return
                }
                val previous = lastPan ?: return
                val image = state.image ?: return
                val scale = graphicsConfiguration.defaultTransform
                lastPan = Point(event.x.toFloat(), event.y.toFloat())
                onPan(
                    (event.x - previous.x) * scale.scaleX.toFloat() / (image.width * state.edit.crop.width),
                    (event.y - previous.y) * scale.scaleY.toFloat() / (image.height * state.edit.crop.height),
                )
            }

            override fun mouseReleased(event: MouseEvent) {
                val selected = draft
                anchor = null
                lastPan = null
                draft = null
                if (selected != null && selected.width >= 0.02f && selected.height >= 0.02f) {
                    val original = state.edit.crop
                    onCrop(Crop(
                        original.left + selected.left * original.width,
                        original.top + selected.top * original.height,
                        original.left + selected.right * original.width,
                        original.top + selected.bottom * original.height,
                    ))
                } else {
                    publish()
                }
            }
        }
        addMouseListener(pointer)
        addMouseMotionListener(pointer)
    }

    private fun imagePoint(event: MouseEvent): Point? {
        val image = state.image ?: return null
        val density = canvas.graphicsConfiguration.defaultTransform
        val width = canvas.width * density.scaleX
        val height = canvas.height * density.scaleY
        val imageWidth = image.width * state.edit.crop.width
        val imageHeight = image.height * state.edit.crop.height
        val fit = min(width / imageWidth, height / imageHeight) * 0.95
        val fittedWidth = imageWidth * fit
        val fittedHeight = imageHeight * fit
        return Point(
            ((event.x * density.scaleX - (width - fittedWidth) / 2) / fittedWidth).toFloat().coerceIn(0f, 1f),
            ((event.y * density.scaleY - (height - fittedHeight) / 2) / fittedHeight).toFloat().coerceIn(0f, 1f),
        )
    }

    fun update(viewport: ViewportState) {
        if (viewport.image !== state.image) histogram = null
        if (viewport.image !== state.image || !viewport.cropping) {
            anchor = null
            draft = null
        }
        if (!viewport.pixelZoom || viewport.image !== state.image) lastPan = null
        state = viewport
        canvas.cursor = Cursor.getPredefinedCursor(when {
            viewport.cropping -> Cursor.CROSSHAIR_CURSOR
            viewport.pixelZoom -> Cursor.MOVE_CURSOR
            else -> Cursor.DEFAULT_CURSOR
        })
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
                // Closing the window cancels pending frames.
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
        pending.set(Frame(
            (canvas.width * transform.scaleX).roundToInt(), (canvas.height * transform.scaleY).roundToInt(),
            state, draft, System.nanoTime(),
        ))
        wake.trySend(Unit)
    }

    private fun reportFailure(failure: Throwable) {
        EventQueue.invokeLater {
            if (!closing) onFailure(failure.message ?: "The Vulkan viewport failed.")
        }
    }

    private fun runViewport(window: NativeLong) {
        val preview = nativeImages.preview_create(window)
            ?: error(nativeImages.image_error()?.takeIf { it.isNotBlank() } ?: "Could not initialize the Vulkan viewport.")
        val trace = System.getenv("RAPIDRAW_COMPOSE_TRACE") != null
        try {
            var uploaded: PreviewImage? = null
            var lastHistogram: HistogramRequest? = null
            var drawn: Frame? = null
            runBlocking {
                val histogramRequests = Channel<HistogramRequest>(Channel.CONFLATED)
                val analytics = launch {
                    try {
                        for (sample in histogramRequests) {
                            if (sample.image !== uploaded) continue
                            val counts = IntArray(PhotoHistogram.WORDS)
                            checkNative(nativeImages.preview_start_histogram(preview, sample.edit.native(), sample.image.mode),
                                "Could not start the histogram.")
                            var status = nativeImages.preview_poll_histogram(preview, counts)
                            while (status == 0) {
                                delay(8)
                                status = nativeImages.preview_poll_histogram(preview, counts)
                            }
                            checkNative(status - 1, "Could not read the histogram.")
                            EventQueue.invokeLater {
                                if (!closing && state.image === sample.image && state.edit == sample.edit) {
                                    histogram = PhotoHistogram(counts)
                                }
                            }
                            // Keep expensive analytics out of the per-frame slider path.
                            delay(75)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        System.err.println("Preview histogram failed: ${failure.message}")
                    }
                }
                for (signal in wake) {
                    val request = pending.get() ?: continue
                    val image = request.state.image
                    if (image != null && image !== uploaded) {
                        when (image) {
                            is DevelopedRaw -> if (!image.upload(preview)) continue
                            is PreviewPixels -> checkNative(
                                nativeImages.preview_upload(preview, image.width, image.height, image.rgba, image.rgba.size),
                                "Could not upload the preview image.",
                            )
                        }
                        uploaded = image
                    }
                    val frame = pending.get()?.takeIf { it.state.image === image } ?: continue
                    if (frame === drawn) continue
                    drawn = frame
                    val view = frame.state
                    val area = frame.draft
                    val position = floatArrayOf(
                        if (view.pixelZoom) 1f else 0f, view.panX, view.panY,
                        area?.left ?: 0f, area?.top ?: 0f, area?.right ?: 0f, area?.bottom ?: 0f,
                    )
                    checkNative(nativeImages.preview_draw(
                        preview, frame.width, frame.height, view.edit.native(), position,
                        image?.mode ?: if (view.pattern) 1 else 0,
                        (if (view.guides) 1 else 0) + (if (view.clipping) 2 else 0),
                    ), "Could not draw the Vulkan viewport.")
                    val sample = image?.let { HistogramRequest(it, view.edit) }
                    if (sample != null && sample != lastHistogram) histogramRequests.trySend(sample)
                    lastHistogram = sample
                    if (trace && view.edit.exposure != 0f && image is DevelopedRaw) {
                        System.err.println("RAW request-to-submit: ${(System.nanoTime() - frame.queuedAt) / 1_000_000.0} ms")
                    }
                }
                analytics.cancel()
            }
        } finally {
            nativeImages.preview_destroy(preview)
        }
    }
}

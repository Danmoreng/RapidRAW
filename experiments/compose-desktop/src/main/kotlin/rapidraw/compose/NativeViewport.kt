package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import com.sun.jna.Native
import com.sun.jna.NativeLong
import java.awt.Canvas
import java.awt.Color
import java.awt.Cursor
import java.awt.EventQueue
import java.awt.Graphics
import java.awt.Panel
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import javax.swing.Timer
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

// Zoom is physical display pixels per source pixel. Zero means fit to the viewport.
internal data class PreviewTransform(val zoom: Float = 0f, val panX: Float = 0f, val panY: Float = 0f)

internal enum class CompareAxis { X, Y }

internal enum class Comparison(
    val code: Int, val label: String, val camera: Boolean = false,
    val axis: CompareAxis? = null, val sideBySide: Boolean = false,
) {
    Off(0, "After"),
    Before(1, "Before"),
    BeforeSplit(3, "Before / After · Left and right", axis = CompareAxis.X),
    BeforeTopBottom(5, "Before / After · Top and bottom", axis = CompareAxis.Y),
    BeforeSideBySide(6, "Before / After · Side by side", sideBySide = true),
    Camera(2, "Camera JPEG", camera = true),
    CameraSplit(4, "Camera JPEG / RAW · Left and right", camera = true, axis = CompareAxis.X),
    CameraTopBottom(7, "Camera JPEG / RAW · Top and bottom", camera = true, axis = CompareAxis.Y),
    CameraSideBySide(8, "Camera JPEG / RAW · Side by side", camera = true, sideBySide = true);

    val split: Boolean get() = axis != null
}

internal data class CullPreview(val image: DevelopedRaw, val edit: Edit)

internal data class ViewportState(
    val image: PreviewImage? = null,
    val pattern: Boolean = false,
    val edit: Edit = Edit(),
    val guides: Boolean = false,
    val clipping: Boolean = false,
    val transform: PreviewTransform = PreviewTransform(),
    val cropping: Boolean = false,
    val cropRatio: Float? = null,
    val drawingHorizon: Boolean = false,
    val horizon: HorizonLine? = null,
    val pickingWhiteBalance: Boolean = false,
    val comparison: Comparison = Comparison.Off,
    val camera: PreviewPixels? = null,
    val splitPosition: Float = 0.5f,
    val secondary: CullPreview? = null,
) {
    val displayedEdit: Edit get() = if (cropping) edit.copy(crop = Crop()) else edit
    val hasPair: Boolean get() = secondary != null || comparison.sideBySide
}

internal class NativeViewport(
    private val onFailure: (String) -> Unit,
    private val onClosed: () -> Unit,
    private val onViewChange: (PreviewTransform) -> Unit,
    private val onCrop: (Crop) -> Unit,
    private val onHorizon: (HorizonLine?, Boolean) -> Unit,
    private val onFocusPhoto: () -> Unit,
    private val onSplitChange: (Float) -> Unit,
    private val onWhiteBalance: (Float, Float, Edit) -> Unit,
) {
    private data class Frame(
        val width: Int, val height: Int, val surfaceWidth: Int, val surfaceHeight: Int,
        val state: ViewportState, val queuedAt: Long,
    )
    private data class Point(val x: Float, val y: Float) {
        fun along(axis: CompareAxis): Float = if (axis == CompareAxis.X) x else y
    }
    private data class ImagePlacement(val extent: Point, val textureScale: Float, val sourceScale: Float) {
        fun bounded(view: PreviewTransform, available: Point): PreviewTransform {
            val limitX = ((1f - available.x / extent.x) / 2f).coerceAtLeast(0f)
            val limitY = ((1f - available.y / extent.y) / 2f).coerceAtLeast(0f)
            return view.copy(panX = view.panX.coerceIn(-limitX, limitX), panY = view.panY.coerceIn(-limitY, limitY))
        }
    }
    private data class PhotoPane(val view: ViewportState, val available: Point, val x: Float)
    private data class CropHandle(val x: Int, val y: Int) {
        val cursor: Int
            get() = when (x to y) {
                -1 to -1 -> Cursor.NW_RESIZE_CURSOR
                1 to -1 -> Cursor.NE_RESIZE_CURSOR
                -1 to 1 -> Cursor.SW_RESIZE_CURSOR
                1 to 1 -> Cursor.SE_RESIZE_CURSOR
                else -> if (x != 0) Cursor.E_RESIZE_CURSOR else if (y != 0) Cursor.N_RESIZE_CURSOR else Cursor.MOVE_CURSOR
            }
    }
    private data class CropDrag(val start: Point, val crop: Crop, val handle: CropHandle)
    private data class HistogramRequest(val image: PreviewImage, val edit: Edit, val comparison: Comparison)

    private val pending = AtomicReference<Frame?>(null)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val nativeSince = AtomicLong()
    private val watchdog = Timer(500) {
        val since = nativeSince.get()
        if (since != 0L && System.nanoTime() - since > 5_000_000_000L) {
            onFailure("Vulkan is not responding. Close RapidRAW and reopen once the GPU is available.")
        }
    }
    private var state = ViewportState()
    private var cropDrag: CropDrag? = null
    private var horizonStart: Point? = null
    private var clickStart: Point? = null
    private var lastPan: Point? = null
    private var panRightPane = false
    private var draggingSplit = false
    private var started = false
    private var workerActive = false
    private var closing = false

    var histogram by mutableStateOf<PhotoHistogram?>(null)
        private set

    private val canvas: Canvas = object : Canvas() {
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
                onFocusPhoto()
                if (state.pickingWhiteBalance) {
                    val uv = displayedPoint(event) ?: return
                    if (uv.x in 0f..1f && uv.y in 0f..1f) onWhiteBalance(uv.x, uv.y, state.edit)
                } else if (state.drawingHorizon) {
                    val point = imagePoint(event) ?: return
                    if (point.x !in 0f..1f || point.y !in 0f..1f) return
                    horizonStart = point
                } else if (state.cropping) {
                    val point = imagePoint(event) ?: return
                    val crop = state.edit.crop.oriented(state.edit.quarterTurns)
                    val handle = cropHandle(event, point, crop) ?: return
                    cropDrag = CropDrag(point, crop, handle)
                    syncCursor(handle)
                } else if (state.comparison.split && overSplit(event)) {
                    draggingSplit = true
                    syncCursor()
                } else {
                    val point = physicalPoint(event)
                    if (displayedPoint(event)?.let { it.x in 0f..1f && it.y in 0f..1f } == true) {
                        clickStart = point
                    }
                    if (state.transform.zoom > 0f) {
                        lastPan = point
                        panRightPane = isRightPane(state, viewportSize(), point)
                    }
                }
            }

            override fun mouseDragged(event: MouseEvent) {
                horizonStart?.let { start ->
                    horizonLine(start, event)?.let { onHorizon(it, false) }
                    return
                }
                if (draggingSplit) {
                    val viewport = viewportSize()
                    val axis = state.comparison.axis ?: return
                    val frame = placement(state, viewport) ?: return
                    val bounds = splitBounds(state, frame, viewport, axis) ?: return
                    onSplitChange(((physicalPoint(event).along(axis) - bounds.start) / (bounds.endInclusive - bounds.start))
                        .coerceIn(0.02f, 0.98f))
                    return
                }
                cropDrag?.let { drag ->
                    val point = imagePoint(event) ?: return
                    val crop = drag.crop
                    val (x, y) = drag.handle
                    val dx = point.x - drag.start.x
                    val dy = point.y - drag.start.y
                    val updated = if (x == 0 && y == 0) {
                        val mx = dx.coerceIn(-crop.left, 1f - crop.right)
                        val my = dy.coerceIn(-crop.top, 1f - crop.bottom)
                        Crop(crop.left + mx, crop.top + my, crop.right + mx, crop.bottom + my)
                    } else if (state.cropRatio != null) {
                        crop.resizeLocked(checkNotNull(state.cropRatio), x, y, dx, dy)
                    } else {
                        val width = min(0.02f, crop.width)
                        val height = min(0.02f, crop.height)
                        Crop(
                            if (x < 0) (crop.left + dx).coerceIn(0f, crop.right - width) else crop.left,
                            if (y < 0) (crop.top + dy).coerceIn(0f, crop.bottom - height) else crop.top,
                            if (x > 0) (crop.right + dx).coerceIn(crop.left + width, 1f) else crop.right,
                            if (y > 0) (crop.bottom + dy).coerceIn(crop.top + height, 1f) else crop.bottom,
                        )
                    }
                    onCrop(updated.unrotated(state.edit.quarterTurns))
                    return
                }
                val point = physicalPoint(event)
                clickStart?.let { start ->
                    if (withinClickDistance(event, start, point)) return
                    clickStart = null
                }
                val previous = lastPan ?: return
                val available = viewportSize()
                val pane = pane(state, available, panRightPane)
                val placement = placement(pane.view, pane.available) ?: return
                lastPan = point
                val transform = bounded(state, available, state.transform)
                onViewChange(bounded(state, available, transform.copy(
                    panX = transform.panX + (point.x - previous.x) / placement.extent.x,
                    panY = transform.panY + (point.y - previous.y) / placement.extent.y,
                )))
            }

            override fun mouseReleased(event: MouseEvent) {
                horizonStart?.let { start ->
                    horizonStart = null
                    onHorizon(horizonLine(start, event), true)
                }
                cropDrag = null
                lastPan = null
                draggingSplit = false
                val point = physicalPoint(event)
                val tap = event.button == MouseEvent.BUTTON1 &&
                    clickStart?.let { withinClickDistance(event, it, point) } == true
                clickStart = null
                if (tap) {
                    if (state.transform.zoom == 0f) zoomAt(point, 1f)
                    else onViewChange(PreviewTransform())
                }
                mouseMoved(event)
            }

            override fun mouseMoved(event: MouseEvent) {
                if (!state.cropping || state.drawingHorizon) {
                    syncCursor(nearSplit = overSplit(event))
                    return
                }
                val point = imagePoint(event) ?: return
                syncCursor(cropHandle(event, point, state.edit.crop.oriented(state.edit.quarterTurns)))
            }

            override fun mouseWheelMoved(event: MouseWheelEvent) {
                if (state.cropping) return
                val available = viewportSize()
                val point = physicalPoint(event)
                val pane = pane(state, available, isRightPane(state, available, point))
                val current = placement(pane.view, pane.available) ?: return
                val fit = placement(pane.view.copy(transform = PreviewTransform()), pane.available) ?: return
                val zoom = (current.sourceScale * exp(-event.preciseWheelRotation * 0.14).toFloat())
                    .coerceIn(min(0.05f, fit.sourceScale), max(2f, fit.sourceScale))
                if (zoom != current.sourceScale) {
                    zoomAt(point, zoom)
                    event.consume()
                }
            }
        }
        addMouseListener(pointer)
        addMouseMotionListener(pointer)
        addMouseWheelListener(pointer)
    }

    // X11 clips the fixed-size Canvas to its native parent while the dividers move.
    val component: Panel = object : Panel(null) {
        override fun doLayout() {
            val screen = graphicsConfiguration?.bounds
            val surfaceWidth = max(width, screen?.width ?: width)
            val surfaceHeight = max(height, screen?.height ?: height)
            if (canvas.width != surfaceWidth || canvas.height != surfaceHeight) {
                canvas.setBounds(0, 0, surfaceWidth, surfaceHeight)
            }
            publish()
        }
    }.apply {
        background = Color(photoMatteChannel, photoMatteChannel, photoMatteChannel)
        add(canvas)
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = doLayout()
        })
        addPropertyChangeListener("graphicsConfiguration") { doLayout() }
    }

    private fun imageExtent(image: PreviewImage, edit: Edit): Point {
        val width = image.width * edit.crop.width
        val height = image.height * edit.crop.height
        return if (edit.turnsSideways) Point(height, width) else Point(width, height)
    }

    private fun placement(view: ViewportState, available: Point): ImagePlacement? {
        val image = view.image ?: return null
        if (available.x <= 0f || available.y <= 0f) return null
        val edit = view.displayedEdit
        val size = imageExtent(image, edit)
        val sourceToTexture = if (edit.turnsSideways) image.sourceHeight.toFloat() / image.height
            else image.sourceWidth.toFloat() / image.width
        val zoom = view.transform.zoom
        val fit = min(available.x / size.x, available.y / size.y)
        // The crop handles extend past the edge of the full image.
        val scale = if (zoom > 0f) zoom * sourceToTexture else fit * if (view.cropping) 0.95f else 1f
        return ImagePlacement(Point(size.x * scale, size.y * scale), scale, scale / sourceToTexture)
    }

    private fun leftPaneWidth(available: Point): Float = ((available.x.toInt() - 2) / 2).toFloat()

    private fun isRightPane(view: ViewportState, available: Point, point: Point): Boolean =
        view.hasPair && point.x >= leftPaneWidth(available) + 2f

    private fun pane(view: ViewportState, available: Point, right: Boolean): PhotoPane {
        if (!view.hasPair) return PhotoPane(view, available, 0f)
        val leftWidth = leftPaneWidth(available)
        if (!right) return PhotoPane(view, Point(leftWidth, available.y), 0f)
        val x = leftWidth + 2f
        val second = view.secondary
        val rightView = if (second == null) view else view.copy(image = second.image, edit = second.edit)
        val rightWidth = if (view.comparison.sideBySide) leftWidth else available.x - x
        return PhotoPane(rightView, Point(rightWidth, available.y), x)
    }

    private fun bounded(view: ViewportState, available: Point, transform: PreviewTransform): PreviewTransform {
        val updated = view.copy(transform = transform)
        val left = pane(updated, available, right = false)
        val first = placement(left.view, left.available)?.bounded(transform, left.available) ?: transform
        if (!view.hasPair) return first
        val right = pane(updated, available, right = true)
        return placement(right.view, right.available)?.bounded(first, right.available) ?: first
    }

    private fun viewportSize(): Point {
        val transform = canvas.graphicsConfiguration.defaultTransform
        return Point((component.width * transform.scaleX).roundToInt().toFloat(), (component.height * transform.scaleY).roundToInt().toFloat())
    }

    private fun physicalPoint(event: MouseEvent): Point {
        val scale = event.component.graphicsConfiguration.defaultTransform
        return Point((event.x * scale.scaleX).toFloat(), (event.y * scale.scaleY).toFloat())
    }

    private fun withinClickDistance(event: MouseEvent, start: Point, end: Point): Boolean {
        val scale = event.component.graphicsConfiguration.defaultTransform
        return abs(end.x - start.x) <= 4 * scale.scaleX && abs(end.y - start.y) <= 4 * scale.scaleY
    }

    private fun zoomAt(point: Point, zoom: Float) {
        val available = viewportSize()
        val pane = pane(state, available, isRightPane(state, available, point))
        val current = placement(pane.view, pane.available) ?: return
        val next = placement(pane.view.copy(transform = PreviewTransform(zoom)), pane.available) ?: return
        val old = bounded(state, available, state.transform)
        val x = point.x - pane.x - pane.available.x / 2f
        val y = point.y - pane.available.y / 2f
        onViewChange(bounded(state, available, PreviewTransform(
            zoom,
            old.panX + x / next.extent.x - x / current.extent.x,
            old.panY + y / next.extent.y - y / current.extent.y,
        )))
    }

    fun place(bounds: Rect) {
        val transform = component.graphicsConfiguration?.defaultTransform ?: return
        val left = (bounds.left / transform.scaleX).roundToInt()
        val top = (bounds.top / transform.scaleY).roundToInt()
        val right = (bounds.right / transform.scaleX).roundToInt()
        val bottom = (bounds.bottom / transform.scaleY).roundToInt()
        val width = (right - left).coerceAtLeast(0)
        val height = (bottom - top).coerceAtLeast(0)
        if (component.x != left || component.y != top || component.width != width || component.height != height) {
            component.setBounds(left, top, width, height)
            component.doLayout()
        }
    }

    private fun cropFit(event: MouseEvent): Point? {
        val density = event.component.graphicsConfiguration.defaultTransform
        val extent = placement(state, viewportSize())?.extent ?: return null
        return Point((extent.x / density.scaleX).toFloat(), (extent.y / density.scaleY).toFloat())
    }

    private fun imagePoint(event: MouseEvent): Point? {
        val (width, height) = cropFit(event) ?: return null
        return Point(
            (event.x - (component.width - width) / 2) / width,
            (event.y - (component.height - height) / 2) / height,
        )
    }

    private fun horizonLine(start: Point, event: MouseEvent): HorizonLine? {
        val end = imagePoint(event) ?: return null
        val (width, height) = cropFit(event) ?: return null
        val x = end.x.coerceIn(0f, 1f)
        val y = end.y.coerceIn(0f, 1f)
        val length = kotlin.math.hypot((x - start.x) * width, (y - start.y) * height)
        return if (length >= 8f) HorizonLine(start.x, start.y, x, y) else null
    }

    private fun displayedPoint(event: MouseEvent): Point? {
        val available = viewportSize()
        val point = physicalPoint(event)
        val pane = pane(state, available, isRightPane(state, available, point))
        val x = point.x - pane.x
        if (x < 0f || x >= pane.available.x) return null
        val geometry = placement(pane.view, pane.available) ?: return null
        val (width, height) = geometry.extent
        val view = bounded(state, available, state.transform)
        return Point(
            (x - (pane.available.x - width) / 2f) / width - view.panX,
            (point.y - (pane.available.y - height) / 2f) / height - view.panY,
        )
    }

    private fun splitBounds(
        view: ViewportState, geometry: ImagePlacement, available: Point, axis: CompareAxis,
    ): ClosedFloatingPointRange<Float>? {
        val pan = geometry.bounded(view.transform, available)
        val extent = geometry.extent.along(axis)
        val limit = available.along(axis)
        val offset = if (axis == CompareAxis.X) pan.panX else pan.panY
        val origin = (limit - extent) / 2f + offset * extent
        val start = origin.coerceAtLeast(0f)
        val end = (origin + extent).coerceAtMost(limit)
        return (start..end).takeIf { end - start >= 2f }
    }

    private fun overSplit(event: MouseEvent): Boolean {
        val axis = state.comparison.axis ?: return false
        val point = displayedPoint(event) ?: return false
        if (point.x !in 0f..1f || point.y !in 0f..1f) return false
        val available = viewportSize()
        val geometry = placement(state, available) ?: return false
        val bounds = splitBounds(state, geometry, available, axis) ?: return false
        val split = bounds.start + state.splitPosition * (bounds.endInclusive - bounds.start)
        val transform = event.component.graphicsConfiguration.defaultTransform
        val scale = if (axis == CompareAxis.X) transform.scaleX else transform.scaleY
        return abs(physicalPoint(event).along(axis) - split) <= 12f * scale
    }

    private fun cropHandle(event: MouseEvent, point: Point, crop: Crop): CropHandle? {
        val (width, height) = cropFit(event) ?: return null
        val toleranceX = min(10f / width, crop.width / 3f)
        val toleranceY = min(10f / height, crop.height / 3f)
        if (point.x !in (crop.left - toleranceX)..(crop.right + toleranceX) ||
            point.y !in (crop.top - toleranceY)..(crop.bottom + toleranceY)) return null
        fun side(position: Float, start: Float, end: Float, tolerance: Float): Int = when {
            abs(position - start) <= tolerance -> -1
            abs(position - end) <= tolerance -> 1
            else -> 0
        }
        return CropHandle(side(point.x, crop.left, crop.right, toleranceX), side(point.y, crop.top, crop.bottom, toleranceY))
    }

    private fun syncCursor(handle: CropHandle? = cropDrag?.handle, nearSplit: Boolean = false) {
        canvas.cursor = Cursor.getPredefinedCursor(when {
            state.drawingHorizon -> Cursor.CROSSHAIR_CURSOR
            state.cropping -> handle?.cursor ?: Cursor.DEFAULT_CURSOR
            state.pickingWhiteBalance -> Cursor.CROSSHAIR_CURSOR
            draggingSplit || nearSplit -> if (state.comparison.axis == CompareAxis.Y) Cursor.N_RESIZE_CURSOR else Cursor.E_RESIZE_CURSOR
            state.transform.zoom > 0f -> Cursor.MOVE_CURSOR
            else -> Cursor.DEFAULT_CURSOR
        })
    }

    fun update(viewport: ViewportState) {
        if (viewport.image !== state.image || viewport.comparison != state.comparison) histogram = null
        if (viewport.image !== state.image || !viewport.cropping || viewport.edit.quarterTurns != state.edit.quarterTurns ||
            viewport.cropRatio != state.cropRatio || viewport.drawingHorizon) cropDrag = null
        if (!viewport.drawingHorizon || viewport.edit.quarterTurns != state.edit.quarterTurns || viewport.image !== state.image) {
            horizonStart = null
        }
        if (viewport.transform.zoom == 0f || viewport.image !== state.image) lastPan = null
        if (viewport.image !== state.image || viewport.comparison != state.comparison || viewport.cropping ||
            viewport.pickingWhiteBalance) clickStart = null
        if (viewport.comparison != state.comparison || viewport.image !== state.image) draggingSplit = false
        state = viewport
        syncCursor()
        publish()
    }

    fun close() {
        if (closing) return
        closing = true
        watchdog.stop()
        pending.set(null)
        wake.cancel()
        if (!workerActive) {
            onClosed()
        } else {
            // A driver call that never returns cannot be interrupted safely.
            // Process exit lets X11 release the peer without racing preview_destroy.
            Timer(2000) {
                if (workerActive) {
                    System.err.println("Vulkan preview did not stop. Exiting RapidRAW.")
                    exitProcess(0)
                }
            }.apply { isRepeats = false; start() }
        }
    }

    private fun start() {
        if (closing || started) return
        started = true
        // The editor hosts this Canvas for the lifetime of the window.
        val (window, clipWindow) = runCatching {
            NativeLong(Native.getComponentID(canvas)) to NativeLong(Native.getComponentID(component))
        }.getOrElse {
            onFailure("Could not obtain the X11 preview window.")
            return
        }
        workerActive = true
        watchdog.start()
        thread(name = "RapidRAW viewport", isDaemon = true) {
            try {
                runViewport(window, clipWindow)
            } catch (_: CancellationException) {
                // Closing the window cancels pending frames.
            } catch (failure: Exception) {
                reportFailure(failure)
            } catch (failure: LinkageError) {
                reportFailure(failure)
            } finally {
                EventQueue.invokeLater {
                    workerActive = false
                    watchdog.stop()
                    if (closing) onClosed()
                }
            }
        }
    }

    private inline fun <T> nativeCall(action: () -> T): T {
        nativeSince.set(System.nanoTime())
        return try { action() } finally { nativeSince.set(0L) }
    }

    private fun publish() {
        if (closing || !canvas.isShowing || canvas.width <= 0 || canvas.height <= 0) return
        if (component.width <= 0 || component.height <= 0) return
        val transform = canvas.graphicsConfiguration.defaultTransform
        pending.set(Frame(
            (component.width * transform.scaleX).roundToInt(), (component.height * transform.scaleY).roundToInt(),
            (canvas.width * transform.scaleX).roundToInt(), (canvas.height * transform.scaleY).roundToInt(),
            state, System.nanoTime(),
        ))
        wake.trySend(Unit)
    }

    private fun reportFailure(failure: Throwable) {
        EventQueue.invokeLater {
            if (!closing) onFailure(failure.message ?: "The Vulkan viewport failed.")
        }
    }

    private fun runViewport(window: NativeLong, clipWindow: NativeLong) {
        val preview = nativeCall { nativeImages.preview_create(window, clipWindow) }
            ?: error(nativeImages.image_error()?.takeIf { it.isNotBlank() } ?: "Could not initialize the Vulkan viewport.")
        val trace = System.getenv("RAPIDRAW_COMPOSE_TRACE") != null
        try {
            var uploaded: PreviewImage? = null
            var cameraUploaded: PreviewPixels? = null
            var secondaryUploaded: DevelopedRaw? = null
            var lastHistogram: HistogramRequest? = null
            var drawn: Frame? = null
            runBlocking {
                val histogramRequests = Channel<HistogramRequest>(Channel.CONFLATED)
                val analytics = launch {
                    try {
                        for (sample in histogramRequests) {
                            if (sample.image !== uploaded || (sample.comparison.camera && cameraUploaded == null)) continue
                            val counts = IntArray(PhotoHistogram.WORDS)
                            checkNative(nativeCall { nativeImages.preview_start_histogram_v3(preview, sample.edit.native(), Edit.NATIVE_LENGTH.toLong(),
                                sample.image.mode, sample.comparison.code) },
                                "Could not start the histogram.")
                            var status = nativeCall { nativeImages.preview_poll_histogram(preview, counts) }
                            while (status == 0) {
                                delay(8)
                                status = nativeCall { nativeImages.preview_poll_histogram(preview, counts) }
                            }
                            checkNative(status - 1, "Could not read the histogram.")
                            EventQueue.invokeLater {
                                if (!closing && state.image === sample.image && state.edit == sample.edit && state.comparison == sample.comparison) {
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
                            is DevelopedRaw -> if (!nativeCall { image.upload(preview) }) continue
                            is PreviewPixels -> checkNative(nativeCall {
                                nativeImages.preview_upload(preview, image.width, image.height, image.rgba, image.rgba.size)
                            },
                                "Could not upload the preview image.",
                            )
                        }
                        uploaded = image
                        cameraUploaded = null
                    }
                    val secondary = request.state.secondary?.image
                    if (secondary !== secondaryUploaded) {
                        if (secondary == null) {
                            nativeCall { nativeImages.preview_clear_secondary(preview) }
                        } else if (!nativeCall { secondary.upload(preview, secondary = true) }) continue
                        secondaryUploaded = secondary
                    }
                    val camera = request.state.camera
                    if (camera != null && camera !== cameraUploaded) {
                        checkNative(nativeCall {
                            nativeImages.preview_upload_camera(preview, camera.width, camera.height, camera.rgba, camera.rgba.size)
                        }, "Could not upload the camera JPEG.")
                        cameraUploaded = camera
                    }
                    val frame = pending.get()?.takeIf {
                        it.state.image === image && it.state.secondary?.image === secondary
                    } ?: continue
                    if (frame.state.comparison.camera && frame.state.camera !== cameraUploaded) continue
                    if (frame === drawn) continue
                    drawn = frame
                    val view = frame.state
                    val available = Point(frame.width.toFloat(), frame.height.toFloat())
                    val second = view.secondary
                    if (second != null && frame.width >= 4) {
                        val left = pane(view, available, right = false)
                        val right = pane(view, available, right = true)
                        val transform = bounded(view, available, view.transform)
                        val position = floatArrayOf(
                            placement(left.view, left.available)?.textureScale ?: 0f, transform.panX, transform.panY,
                            placement(right.view, right.available)?.textureScale ?: 0f, transform.panX, transform.panY,
                        )
                        checkNative(nativeCall {
                            nativeImages.preview_draw_pair(
                                preview, intArrayOf(frame.width, frame.height, frame.surfaceWidth, frame.surfaceHeight),
                                view.edit.native(), second.edit.native(), Edit.NATIVE_LENGTH.toLong(), position,
                            )
                        }, "Could not draw the RAW pair.")
                        lastHistogram = null
                        continue
                    }
                    val area = view.edit.crop.oriented(view.edit.quarterTurns).takeIf { view.cropping }
                    val left = pane(view, available, right = false)
                    val geometry = placement(left.view, left.available)
                    val transform = bounded(view, available, view.transform)
                    val bounds = view.comparison.axis?.let { axis ->
                        geometry?.let { splitBounds(view, it, available, axis) }
                    }
                    val split = bounds?.let { it.start + view.splitPosition * (it.endInclusive - it.start) } ?: -1f
                    val horizon = view.horizon
                    val position = floatArrayOf(
                        geometry?.textureScale ?: 0f, transform.panX, transform.panY,
                        area?.left ?: 0f, area?.top ?: 0f, area?.right ?: 0f, area?.bottom ?: 0f,
                        split.roundToInt().toFloat(),
                        horizon?.x1 ?: 0f, horizon?.y1 ?: 0f, horizon?.x2 ?: 0f, horizon?.y2 ?: 0f,
                    )
                    checkNative(nativeCall { nativeImages.preview_draw_v4(
                        preview, frame.width, frame.height, frame.surfaceWidth, frame.surfaceHeight, view.displayedEdit.native(), Edit.NATIVE_LENGTH.toLong(), position,
                        image?.mode ?: if (view.pattern) 1 else 0,
                        (if (view.guides) 1 else 0) + (if (view.clipping) 2 else 0),
                        view.comparison.code,
                    ) }, "Could not draw the Vulkan viewport.")
                    val sample = image?.let { HistogramRequest(it, view.edit, view.comparison) }
                    if (sample != null && sample != lastHistogram) histogramRequests.trySend(sample)
                    lastHistogram = sample
                    if (trace && view.edit.exposure != 0f && image is DevelopedRaw) {
                        System.err.println("RAW request-to-submit: ${(System.nanoTime() - frame.queuedAt) / 1_000_000.0} ms")
                    }
                }
                analytics.cancel()
            }
        } finally {
            nativeCall { nativeImages.preview_destroy(preview) }
        }
    }
}

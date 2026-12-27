package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import java.awt.Canvas
import java.awt.Color
import java.awt.Cursor
import java.awt.EventQueue
import java.awt.Graphics
import java.awt.Panel
import java.awt.Point as AwtPoint
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

internal const val maxComparisonPhotos = 6

internal data class CullPreview(val photo: PhotoId, val image: PreviewImage?, val recipe: Recipe)

internal data class CullView(val generation: Long, val previews: List<CullPreview>, val focused: Int, val useCrops: Boolean) {
    fun displayedEdit(index: Int): Edit {
        val edit = previews[index].recipe.edit
        return if (useCrops || edit.crop == Crop()) edit else edit.copy(crop = Crop())
    }
}

internal enum class ScopeKind(val code: Int) { Rgb(0), Luma(1), Parade(2), Vectorscope(3) }

internal data class ScopeSelection(val kind: ScopeKind, val selectedMaskOnly: Boolean = false)

internal data class PhotoScope(
    val selection: ScopeSelection, val mask: Int?, val rgba: ByteArray,
    val readbackBytes: Long, val validPixels: Int, val coveredPixels: Double,
) {
    companion object {
        const val SIDE = 256
        const val BYTES = SIDE * SIDE * 4
    }
}

internal enum class CompositionGrid(val label: String, private val code: Int) {
    None("No grid", 0),
    Thirds("3 × 3", 1),
    SubdividedThirds("3 × 3 with subdivisions", 2),
    GoldenRatio("Golden ratio", 3),
    SpiralBottomRight("Golden spiral · lower right", 4),
    SpiralBottomLeft("Golden spiral · lower left", 5),
    SpiralTopRight("Golden spiral · upper right", 6),
    SpiralTopLeft("Golden spiral · upper left", 7),
    ;

    // preview_draw_v4 reserves bits 7–10 for a grid code plus one.
    val viewFlag: Int get() = (code + 1) shl 7
}

internal data class ViewportState(
    val image: PreviewImage? = null,
    val denoised: DenoisedPreview? = null,
    val photo: PhotoId? = null,
    val pattern: Boolean = false,
    val edit: Edit = Edit(),
    val healing: HealingRecipe = HealingRecipe.Empty,
    val masks: List<LocalMask> = emptyList(),
    val selectedScopeMask: Int? = null,
    val maskOverlay: Int? = null,
    val maskDrawing: MaskKind? = null,
    val brushRadius: Float? = null,
    val findingHealingSource: Boolean = false,
    val grid: CompositionGrid = CompositionGrid.None,
    val clipping: Boolean = false,
    val transform: PreviewTransform = PreviewTransform(),
    val cropping: Boolean = false,
    val cropImageAspect: Float? = null,
    val drawingHorizon: Boolean = false,
    val horizon: HorizonLine? = null,
    val drawingPerspective: Boolean = false,
    val perspectiveOverlay: List<PerspectiveGuide> = emptyList(),
    val pickingWhiteBalance: Boolean = false,
    val comparison: Comparison = Comparison.Off,
    val camera: PreviewPixels? = null,
    val splitPosition: Float = 0.5f,
    val cull: CullView? = null,
    val photoFullscreen: Boolean = false,
) {
    val displayedEdit: Edit get() = when {
        drawingPerspective -> edit.copy(crop = Crop(), angle = 0f, perspective = perspectiveOverlay)
        cropping -> edit.copy(crop = Crop())
        else -> edit
    }
}

internal class NativeViewport(
    private val onFailure: (String?) -> Unit,
    private val onClosed: () -> Unit,
    private val onViewChange: (PreviewTransform) -> Unit,
    private val onCrop: (Crop) -> Unit,
    private val onApplyCrop: () -> Unit,
    private val onHorizon: (HorizonLine?, Boolean) -> Unit,
    private val onPerspectiveLine: (HorizonLine?, Boolean) -> Unit,
    private val onFocusPhoto: () -> Unit,
    private val onExitPhotoFullscreen: () -> Unit,
    private val onFocusCull: (Int) -> Unit,
    private val onSplitChange: (Float) -> Unit,
    private val onWhiteBalance: (Float, Float, Edit) -> Unit,
    private val onHealingStroke: (FloatArray, Float, Edit) -> Unit,
    private val onMaskStroke: (FloatArray, Edit) -> Unit,
    private val onHealingFailure: (String) -> Unit,
    private val prepareContextMenu: () -> Boolean,
    private val startupTrace: (String) -> Unit,
) {
    var adapterName by mutableStateOf<String?>(null)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var canRetry by mutableStateOf(false)
        private set

    var contextMenuAnchor by mutableStateOf<AwtPoint?>(null)
        private set

    fun dismissContextMenu() {
        contextMenuAnchor = null
    }

    private data class Frame(
        val width: Int, val height: Int, val surfaceWidth: Int, val surfaceHeight: Int,
        val state: ViewportState, val queuedAt: Long, val brush: Point?,
        val healing: HealingPatch?, val cullHealing: List<HealingPatch?>, val maskGuide: HorizonLine?,
        val modalDim: Float, val scope: ScopeTicket?,
    )
    private data class Point(val x: Float, val y: Float) {
        fun along(axis: CompareAxis): Float = if (axis == CompareAxis.X) x else y
    }
    private data class ImagePlacement(val extent: Point, val textureScale: Float, val sourceScale: Float) {
        fun panLimit(available: Point) = Point(
            ((1f - available.x / extent.x) / 2f).coerceAtLeast(0f),
            ((1f - available.y / extent.y) / 2f).coerceAtLeast(0f),
        )
        fun bounded(view: PreviewTransform, available: Point): PreviewTransform {
            val (limitX, limitY) = panLimit(available)
            return view.copy(panX = view.panX.coerceIn(-limitX, limitX), panY = view.panY.coerceIn(-limitY, limitY))
        }
    }
    private data class PaneBounds(val x: Int, val y: Int, val width: Int, val height: Int) {
        val size get() = Point(width.toFloat(), height.toFloat())
        fun contains(point: Point) = point.x >= x && point.y >= y && point.x < x + width && point.y < y + height
    }
    private data class PhotoPane(val view: ViewportState, val bounds: PaneBounds) {
        val available get() = bounds.size
    }
    private data class CropHandle(val x: Int, val y: Int) {
        val moves get() = x == 0 && y == 0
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
    private data class HistogramRequest(
        val image: PreviewImage, val denoised: DenoisedPreview?, val edit: Edit, val comparison: Comparison, val healing: HealingPatch?,
        val masks: List<LocalMask>,
    )
    private data class ScopeRequest(
        val selection: ScopeSelection, val photo: PhotoId?, val image: PreviewImage, val denoised: DenoisedPreview?,
        val edit: Edit, val comparison: Comparison, val camera: PreviewPixels?, val healing: HealingPatch?,
        val masks: List<LocalMask>, val mask: Int?, val width: Int, val height: Int, val transform: PreviewTransform,
    )
    private data class ScopeTicket(val generation: Long, val request: ScopeRequest)

    private val pending = AtomicReference<Frame?>(null)
    private val latestScope = AtomicReference<ScopeTicket?>(null)
    private var scopeGeneration = 0L
    private val scopeProbe = System.getenv("RAPIDRAW_COMPOSE_SCOPE_PROBE")?.split(':', limit = 2)?.let { names ->
        ScopeKind.entries.firstOrNull { it.name.equals(names[0], ignoreCase = true) }
            ?.let { ScopeSelection(it, selectedMaskOnly = names.getOrNull(1) == "mask") }
    }
    private var scopeSelection: ScopeSelection? = scopeProbe
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private data class NativeOperation(val label: String, val startedAt: Long)
    private val activeOperation = AtomicReference<NativeOperation?>(null)
    private var reportedOperation: NativeOperation? = null
    private val watchdog = Timer(500) {
        val operation = activeOperation.get()
        if (operation != null && operation !== reportedOperation &&
            System.nanoTime() - operation.startedAt > 5_000_000_000L) {
            reportedOperation = operation
            status = "Waiting for the Vulkan preview…"
            System.err.println("RapidRAW Vulkan is taking longer than expected: ${operation.label}")
        }
    }
    private val frameRetry = Timer(150) { publish() }.apply { isRepeats = false }
    private val deviceRetry = Timer(250) {
        requestStart = true
        publish()
    }.apply { isRepeats = false }
    private var state = ViewportState()
    private var modalDim = 0f
    private val healingWorker = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val healing = HealingPreview(healingWorker, ::publish, onHealingFailure)
    private val cullHealing = List(maxComparisonPhotos) { HealingPreview(healingWorker, ::publish, onHealingFailure) }
    private var stroke: MutableList<Point>? = null
    private var brushCursor: Point? = null
    private var cropDrag: CropDrag? = null
    private var horizonStart: Point? = null
    private var clickStart: Point? = null
    private var lastPan: Point? = null
    private var panPaneIndex = 0
    private var draggingSplit = false
    private var requestStart = true
    private var failedStarts = 0
    private var workerActive = false
    private var closing = false
    private val windows = Platform.isWindows()
    private var hostReady = !windows
    private var frameReady = !windows
    private var editorVisible = true
    private val matteColor = Color(photoMatteChannel, photoMatteChannel, photoMatteChannel)

    var histogram by mutableStateOf<PhotoHistogram?>(null)
        private set
    var scope by mutableStateOf<PhotoScope?>(null)
        private set

    fun selectScope(selection: ScopeSelection?) {
        if (scopeSelection == selection) return
        scopeSelection = selection
        scope = null
        publish()
    }

    private val canvas: Canvas = object : Canvas() {
        override fun paint(graphics: Graphics) = publish()
        override fun update(graphics: Graphics) = publish()
    }.apply {
        background = matteColor
        isFocusable = false
        addHierarchyListener {
            if (canRender()) publish() else pending.set(null)
        }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = publish()
        })
        addPropertyChangeListener("graphicsConfiguration") { publish() }
        val pointer = object : MouseAdapter() {
            override fun mousePressed(event: MouseEvent) {
                if (modalDim != 0f) return
                val brush = state.brushRadius != null
                val drawing = brush || state.maskDrawing != null
                val pan = drawing && event.button == MouseEvent.BUTTON2
                if ((!pan && event.button != MouseEvent.BUTTON1) || (state.image == null && state.cull == null)) return
                onFocusPhoto()
                if (drawing && !pan) {
                    if (state.findingHealingSource) return
                    val cursor = brushPoint(event) ?: return
                    stroke = mutableListOf(cursor)
                    if (brush) setBrushCursor(cursor)
                } else if (state.pickingWhiteBalance) {
                    val uv = displayedPoint(event) ?: return
                    if (uv.x in 0f..1f && uv.y in 0f..1f) onWhiteBalance(uv.x, uv.y, state.edit)
                } else if (state.drawingHorizon || state.drawingPerspective) {
                    val point = imagePoint(event) ?: return
                    if (point.x !in 0f..1f || point.y !in 0f..1f) return
                    horizonStart = point
                } else if (state.cropping) {
                    val point = imagePoint(event) ?: return
                    val crop = state.edit.crop.oriented(state.edit.quarterTurns)
                    val handle = cropHandle(event, point, crop) ?: return
                    cropDrag = CropDrag(point, crop, handle)
                    if (handle.moves) clickStart = physicalPoint(event)
                    syncCursor(handle)
                } else if (state.comparison.split && overSplit(event)) {
                    draggingSplit = true
                    syncCursor()
                } else {
                    val point = physicalPoint(event)
                    val index = panes(state, viewportSize()).indexOfFirst { it.bounds.contains(point) }
                    if (index < 0) return
                    if (state.cull != null) onFocusCull(index)
                    if (!pan && displayedPoint(event)?.let { it.x in 0f..1f && it.y in 0f..1f } == true) {
                        clickStart = point
                    }
                    if (state.transform.zoom > 0f) {
                        lastPan = point
                        panPaneIndex = index
                    }
                }
            }

            override fun mouseDragged(event: MouseEvent) {
                stroke?.let { points ->
                    trackStroke(points, event)
                    return
                }
                horizonStart?.let { start ->
                    sendGuideLine(horizonLine(start, event), false)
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
                val point = physicalPoint(event)
                clickStart?.let { start ->
                    if (withinClickDistance(event, start, point)) return
                    clickStart = null
                }
                cropDrag?.let { drag ->
                    val cursor = imagePoint(event) ?: return
                    val crop = drag.crop
                    val (x, y) = drag.handle
                    val dx = cursor.x - drag.start.x
                    val dy = cursor.y - drag.start.y
                    val edit = state.edit
                    val updated = if (drag.handle.moves) {
                        val mx = dx.coerceIn(-crop.left, 1f - crop.right)
                        val my = dy.coerceIn(-crop.top, 1f - crop.bottom)
                        Crop(crop.left + mx, crop.top + my, crop.right + mx, crop.bottom + my)
                    } else if (edit.cropAspect != CropAspect.Free) {
                        crop.resizeLocked(edit.cropAspect.oriented(edit.quarterTurns), state.cropImageAspect ?: return,
                            edit.crop.oriented(edit.quarterTurns), x, y, dx, dy)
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
                    onCrop(updated.unrotated(edit.quarterTurns))
                    return
                }
                val previous = lastPan ?: return
                val available = viewportSize()
                val pane = panes(state, available).getOrNull(panPaneIndex) ?: return
                val placement = placement(pane.view, pane.available) ?: return
                lastPan = point
                val transform = placement.bounded(bounded(state, available, state.transform), pane.available)
                onViewChange(bounded(state, available, transform.copy(
                    panX = transform.panX + (point.x - previous.x) / placement.extent.x,
                    panY = transform.panY + (point.y - previous.y) / placement.extent.y,
                )))
            }

            override fun mouseReleased(event: MouseEvent) {
                if (event.button == MouseEvent.BUTTON3) {
                    if (modalDim != 0f) return
                    stroke = null
                    horizonStart = null
                    cropDrag = null
                    lastPan = null
                    clickStart = null
                    draggingSplit = false
                    if (prepareContextMenu()) {
                        contextMenuAnchor = SwingUtilities.convertPoint(event.component, event.point, component)
                    }
                    return
                }
                if (event.button == MouseEvent.BUTTON1) {
                    stroke?.let { points ->
                        stroke = null
                        trackStroke(points, event)
                        val coordinates = FloatArray(points.size * 2)
                        for ((index, point) in points.withIndex()) {
                            coordinates[2 * index] = point.x
                            coordinates[2 * index + 1] = point.y
                        }
                        if (state.maskDrawing != null) onMaskStroke(coordinates, state.edit)
                        else state.brushRadius?.let { onHealingStroke(coordinates, it, state.edit) }
                        return
                    }
                }
                horizonStart?.let { start ->
                    horizonStart = null
                    sendGuideLine(horizonLine(start, event), true)
                }
                cropDrag = null
                lastPan = null
                draggingSplit = false
                val point = physicalPoint(event)
                val tap = event.button == MouseEvent.BUTTON1 &&
                    clickStart?.let { withinClickDistance(event, it, point) } == true
                clickStart = null
                if (tap && modalDim == 0f) {
                    if (state.cropping) {
                        if (event.clickCount == 2) onApplyCrop()
                    } else if (state.photoFullscreen) {
                        if (event.clickCount == 2) onExitPhotoFullscreen()
                    } else if (state.transform.zoom == 0f) zoomAt(point, 1f)
                    else onViewChange(PreviewTransform())
                }
                mouseMoved(event)
            }

            override fun mouseMoved(event: MouseEvent) {
                if (state.brushRadius != null) {
                    setBrushCursor(brushPoint(event))
                    return
                }
                if (!state.cropping || state.drawingHorizon || state.drawingPerspective) {
                    syncCursor(nearSplit = overSplit(event))
                    return
                }
                val point = imagePoint(event) ?: return
                syncCursor(cropHandle(event, point, state.edit.crop.oriented(state.edit.quarterTurns)))
            }

            override fun mouseExited(event: MouseEvent) = setBrushCursor(null)

            override fun mouseWheelMoved(event: MouseWheelEvent) {
                if (modalDim != 0f || state.cropping || stroke != null) return
                val available = viewportSize()
                val point = physicalPoint(event)
                val pane = paneAt(state, available, point) ?: return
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

    // The native parent clips the fixed-size Canvas while the dividers move.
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
        background = matteColor
        isVisible = frameReady
        add(canvas)
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = doLayout()
        })
        addPropertyChangeListener("graphicsConfiguration") { doLayout() }
    }

    fun hostShown() {
        hostReady = true
    }

    fun setVisible(visible: Boolean) {
        editorVisible = visible
        component.isVisible = visible && frameReady
        if (visible) publish() else pending.set(null)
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

    private fun panes(view: ViewportState, available: Point): List<PhotoPane> {
        val width = available.x.toInt()
        val height = available.y.toInt()
        val cull = view.cull
        if (cull != null) {
            val gap = 2
            val columns = if (cull.previews.size <= 4) 2 else 3
            val rows = (cull.previews.size + columns - 1) / columns
            val contentWidth = width - (columns - 1) * gap
            val contentHeight = height - (rows - 1) * gap
            if (contentWidth < columns || contentHeight < rows) return emptyList()
            return cull.previews.mapIndexed { index, preview ->
                val column = index % columns
                val row = index / columns
                val x = contentWidth * column / columns
                val y = contentHeight * row / rows
                val paneWidth = contentWidth * (column + 1) / columns - x
                val paneHeight = contentHeight * (row + 1) / rows - y
                PhotoPane(view.copy(image = preview.image, edit = cull.displayedEdit(index)),
                    PaneBounds(x + column * gap, y + row * gap, paneWidth, paneHeight))
            }
        }
        if (!view.comparison.sideBySide || width < 4) return listOf(PhotoPane(view, PaneBounds(0, 0, width, height)))
        val paneWidth = (width - 2) / 2
        return listOf(PhotoPane(view, PaneBounds(0, 0, paneWidth, height)),
            PhotoPane(view, PaneBounds(paneWidth + 2, 0, paneWidth, height)))
    }

    private fun paneAt(view: ViewportState, available: Point, point: Point): PhotoPane? =
        panes(view, available).firstOrNull { it.bounds.contains(point) }

    fun reframeComparison(useCrops: Boolean): PreviewTransform {
        val old = state.transform
        val group = state.cull ?: return old
        if (group.useCrops == useCrops || old.zoom == 0f) return old
        val edit = group.previews[group.focused].recipe.edit
        if (edit.crop == Crop()) return old
        val area = if (canvas.graphicsConfiguration != null) viewportSize() else Point(0f, 0f)
        val pane = panes(state, area).getOrNull(group.focused)
        val current = pane?.let { placement(it.view, it.available)?.bounded(old, it.available) } ?: old
        val crop = edit.crop.oriented(edit.quarterTurns)
        fun pan(offset: Float, start: Float, size: Float): Float {
            val center = 0.5f - offset
            val target = if (useCrops) (center - start) / size else start + center * size
            return 0.5f - target.coerceIn(0f, 1f)
        }
        val next = old.copy(panX = pan(current.panX, crop.left, crop.width), panY = pan(current.panY, crop.top, crop.height))
        if (pane == null) return next
        val nextEdit = group.copy(useCrops = useCrops).displayedEdit(group.focused)
        return placement(pane.view.copy(edit = nextEdit), pane.available)?.bounded(next, pane.available) ?: next
    }

    private fun bounded(view: ViewportState, available: Point, transform: PreviewTransform): PreviewTransform {
        val panes = panes(view.copy(transform = transform), available)
        if (view.cull == null) {
            val first = panes.first()
            return placement(first.view, first.available)?.bounded(transform, first.available) ?: transform
        }
        var x = 0f
        var y = 0f
        for (pane in panes) {
            val limit = placement(pane.view, pane.available)?.panLimit(pane.available) ?: continue
            x = max(x, limit.x)
            y = max(y, limit.y)
        }
        return transform.copy(panX = transform.panX.coerceIn(-x, x), panY = transform.panY.coerceIn(-y, y))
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
        val pane = paneAt(state, available, point) ?: return
        val current = placement(pane.view, pane.available) ?: return
        val next = placement(pane.view.copy(transform = PreviewTransform(zoom)), pane.available) ?: return
        val old = current.bounded(bounded(state, available, state.transform), pane.available)
        val x = point.x - pane.bounds.x - pane.available.x / 2f
        val y = point.y - pane.bounds.y - pane.available.y / 2f
        onViewChange(bounded(state, available, PreviewTransform(
            zoom,
            old.panX + x / next.extent.x - x / current.extent.x,
            old.panY + y / next.extent.y - y / current.extent.y,
        )))
    }

    fun stepCenteredZoom(increase: Boolean) {
        val available = viewportSize()
        val pane = panes(state, available).getOrNull(state.cull?.focused ?: 0) ?: return
        val current = placement(pane.view, pane.available) ?: return
        val fit = placement(pane.view.copy(transform = PreviewTransform()), pane.available) ?: return
        val factor = if (increase) 1.25f else 0.8f
        val next = (current.sourceScale * factor).coerceIn(min(0.05f, fit.sourceScale), max(2f, fit.sourceScale))
        val center = Point(pane.bounds.x + pane.available.x / 2f, pane.bounds.y + pane.available.y / 2f)
        zoomAt(center, next)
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

    private fun sendGuideLine(line: HorizonLine?, finish: Boolean) {
        if (state.drawingPerspective) onPerspectiveLine(line, finish) else onHorizon(line, finish)
    }

    private fun displayedPoint(event: MouseEvent): Point? {
        val available = viewportSize()
        val point = physicalPoint(event)
        val pane = paneAt(state, available, point) ?: return null
        val x = point.x - pane.bounds.x
        val y = point.y - pane.bounds.y
        val geometry = placement(pane.view, pane.available) ?: return null
        val (width, height) = geometry.extent
        val view = geometry.bounded(bounded(state, available, state.transform), pane.available)
        return Point(
            (x - (pane.available.x - width) / 2f) / width - view.panX,
            (y - (pane.available.y - height) / 2f) / height - view.panY,
        )
    }

    private fun brushPoint(event: MouseEvent): Point? =
        displayedPoint(event)?.takeIf { it.x in 0f..1f && it.y in 0f..1f }

    private fun trackStroke(points: MutableList<Point>, event: MouseEvent) {
        val kind = state.maskDrawing
        if (kind?.range == true) return
        if (kind?.dragGuide == true) {
            displayedPoint(event)?.let {
                val end = Point(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f))
                if (points.size == 1) points += end else points[1] = end
            }
            publish()
        } else {
            val cursor = brushPoint(event)
            val limit = if (kind == MaskKind.Brush) maximumMaskPoints else maximumBrushPoints
            if (cursor != null && points.size < limit && cursor != points.last()) points += cursor
            setBrushCursor(cursor)
        }
    }

    private fun setBrushCursor(point: Point?) {
        if (brushCursor == point) return
        brushCursor = point
        publish()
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
            state.drawingHorizon || state.drawingPerspective -> Cursor.CROSSHAIR_CURSOR
            state.cropping -> handle?.cursor ?: Cursor.DEFAULT_CURSOR
            state.pickingWhiteBalance -> Cursor.CROSSHAIR_CURSOR
            state.brushRadius != null || state.maskDrawing != null -> Cursor.CROSSHAIR_CURSOR
            draggingSplit || nearSplit -> if (state.comparison.axis == CompareAxis.Y) Cursor.N_RESIZE_CURSOR else Cursor.E_RESIZE_CURSOR
            state.transform.zoom > 0f -> Cursor.MOVE_CURSOR
            else -> Cursor.DEFAULT_CURSOR
        })
    }

    fun setModalDim(dim: Float) {
        if (modalDim == dim) return
        modalDim = dim
        publish()
    }

    fun update(viewport: ViewportState) {
        val changedGroup = viewport.cull?.generation != state.cull?.generation ||
            viewport.cull?.useCrops != state.cull?.useCrops
        if (viewport.image !== state.image || viewport.comparison != state.comparison) histogram = null
        if (viewport.image !== state.image || !viewport.cropping || viewport.edit.quarterTurns != state.edit.quarterTurns ||
            viewport.edit.cropAspect != state.edit.cropAspect || viewport.drawingHorizon || viewport.drawingPerspective) cropDrag = null
        if ((!viewport.drawingHorizon && !viewport.drawingPerspective) || viewport.edit.quarterTurns != state.edit.quarterTurns ||
            viewport.image !== state.image || viewport.drawingPerspective != state.drawingPerspective) {
            horizonStart = null
        }
        if (viewport.transform.zoom == 0f || viewport.image !== state.image || changedGroup) lastPan = null
        if (viewport.image !== state.image || viewport.comparison != state.comparison || viewport.cropping != state.cropping ||
            viewport.cropping && cropDrag == null || viewport.pickingWhiteBalance || changedGroup) clickStart = null
        if (viewport.comparison != state.comparison || viewport.image !== state.image) draggingSplit = false
        if (viewport.findingHealingSource || (viewport.brushRadius == null && viewport.maskDrawing == null) ||
            viewport.maskDrawing != state.maskDrawing ||
            viewport.photo != state.photo || viewport.image !== state.image ||
            viewport.transform != state.transform || viewport.edit != state.edit) {
            stroke = null
            brushCursor = null
        }
        state = viewport
        healing.update(viewport.image, viewport.photo, viewport.healing, viewport.denoised)
        for ((index, preview) in cullHealing.withIndex()) {
            val entry = viewport.cull?.previews?.getOrNull(index)
            preview.update(entry?.image, entry?.photo, entry?.recipe?.healing ?: HealingRecipe.Empty)
        }
        syncCursor()
        publish()
    }

    fun close() {
        if (closing) return
        closing = true
        healing.update(null, null, HealingRecipe.Empty)
        cullHealing.forEach { it.update(null, null, HealingRecipe.Empty) }
        healingWorker.cancel()
        watchdog.stop()
        frameRetry.stop()
        deviceRetry.stop()
        pending.set(null)
        wake.cancel()
        if (!workerActive) {
            onClosed()
        } else {
            // A driver call that never returns cannot be interrupted safely.
            // Process exit releases the peer without racing preview_destroy.
            Timer(2000) {
                if (workerActive) {
                    System.err.println("Vulkan preview did not stop. Exiting RapidRAW.")
                    exitProcess(0)
                }
            }.apply { isRepeats = false; start() }
        }
    }

    private fun start() {
        if (closing || workerActive || !requestStart) return
        requestStart = false
        canRetry = false
        // The editor hosts this Canvas for the lifetime of the window.
        val (window, clipWindow) = runCatching {
            Native.getComponentPointer(canvas) to Native.getComponentPointer(component)
        }.getOrElse {
            workerFinished(IllegalStateException("Could not obtain the native preview window.", it))
            return
        }
        workerActive = true
        watchdog.start()
        thread(name = "RapidRAW viewport", isDaemon = true) {
            var failure: Throwable? = null
            try {
                runViewport(window, clipWindow)
            } catch (_: CancellationException) {
                // Closing the window cancels pending frames.
            } catch (problem: Exception) {
                failure = problem
            } catch (problem: LinkageError) {
                failure = problem
            } finally {
                EventQueue.invokeLater { workerFinished(failure) }
            }
        }
    }

    private fun workerFinished(failure: Throwable?) {
        workerActive = false
        adapterName = null
        watchdog.stop()
        status = null
        reportedOperation = null
        if (closing) {
            onClosed()
        } else if (failure != null) {
            if (windows) {
                frameReady = false
                setVisible(editorVisible)
            }
            val message = failure.message ?: "The Vulkan viewport failed."
            System.err.println("RapidRAW Vulkan preview failed: $message")
            onFailure(message)
            if (failure !is LinkageError && failedStarts < 2) {
                failedStarts++
                status = "Restarting the Vulkan preview…"
                deviceRetry.initialDelay = 250 * failedStarts
                deviceRetry.restart()
            } else {
                canRetry = true
            }
        }
    }

    fun retry() {
        if (closing || !canRetry) return
        failedStarts = 0
        requestStart = true
        publish()
    }

    fun redraw() = publish()

    private inline fun <T> nativeCall(label: String = "preview update", action: () -> T): T {
        val operation = NativeOperation(label, System.nanoTime())
        activeOperation.set(operation)
        return try { action() } finally {
            activeOperation.set(null)
            val elapsed = System.nanoTime() - operation.startedAt
            if (elapsed >= 5_000_000_000L) {
                System.err.println("RapidRAW Vulkan resumed from $label after ${elapsed / 1_000_000} ms")
                EventQueue.invokeLater {
                    if (reportedOperation === operation) {
                        reportedOperation = null
                        status = null
                    }
                }
            }
        }
    }

    private fun canRender(): Boolean {
        if (!hostReady || !editorVisible) return false
        // Win32 can present to a realized HWND while it is hidden. Compose paints the matte until we show it.
        return canvas.isShowing || windows && !frameReady && canvas.isDisplayable && canvas.parent?.parent?.isShowing == true
    }

    private fun publish() {
        if (closing || !canRender() || canvas.width <= 0 || canvas.height <= 0) return
        if (component.width <= 0 || component.height <= 0) return
        val transform = canvas.graphicsConfiguration.defaultTransform
        val width = (component.width * transform.scaleX).roundToInt()
        val height = (component.height * transform.scaleY).roundToInt()
        val guide = stroke?.takeIf { it.size >= 2 && state.maskDrawing?.dragGuide == true }
            ?.let { HorizonLine(it.first().x, it.first().y, it.last().x, it.last().y) }
        val request = scopeSelection?.let { selection ->
            val image = state.image ?: return@let null
            if (state.cull != null) return@let null
            val mask = if (selection.selectedMaskOnly) {
                if (state.comparison == Comparison.Before || state.comparison == Comparison.Camera) return@let null
                state.selectedScopeMask?.takeIf { it in state.masks.indices } ?: return@let null
            } else null
            ScopeRequest(selection, state.photo, image, state.denoised, state.displayedEdit, state.comparison,
                state.camera, healing.patch, state.masks, mask, width, height, state.transform)
        }
        val previousScope = latestScope.get()
        val ticket = if (previousScope?.request == request) previousScope
            else request?.let { ScopeTicket(++scopeGeneration, it) }
        if (previousScope != ticket) {
            latestScope.set(ticket)
            scope = null
        }
        pending.set(Frame(
            width, height,
            (canvas.width * transform.scaleX).roundToInt(), (canvas.height * transform.scaleY).roundToInt(),
            state, System.nanoTime(), brushCursor, healing.patch, cullHealing.map { it.patch }, guide, modalDim, ticket,
        ))
        start()
        wake.trySend(Unit)
    }

    private fun presented(preview: Pointer): Boolean {
        if (nativeImages.preview_frame_presented(preview) != 0) return true
        EventQueue.invokeLater {
            if (!closing && canRender()) frameRetry.restart()
        }
        return false
    }

    private fun drawCull(preview: Pointer, frame: Frame, cull: CullView, available: Point) {
        val view = frame.state
        val panes = panes(view, available)
        if (panes.isEmpty()) return
        val rectangles = IntArray(panes.size * 4)
        val modes = IntArray(panes.size)
        val edits = FloatArray(panes.size * Edit.NATIVE_LENGTH)
        val positions = FloatArray(panes.size * 3)
        val linked = bounded(view, available, view.transform)
        panes.forEachIndexed { index, pane ->
            val (x, y, width, height) = pane.bounds
            val rect = index * 4
            rectangles[rect] = x
            rectangles[rect + 1] = y
            rectangles[rect + 2] = width
            rectangles[rect + 3] = height
            modes[index] = pane.view.image?.mode ?: 0
            pane.view.edit.native().copyInto(edits, index * Edit.NATIVE_LENGTH)
            val geometry = placement(pane.view, pane.available) ?: return@forEachIndexed
            val local = geometry.bounded(linked, pane.available)
            val position = index * 3
            positions[position] = geometry.textureScale
            positions[position + 1] = local.panX
            positions[position + 2] = local.panY
        }
        checkNative(nativeCall("preview.draw_comparison") {
            nativeImages.preview_draw_cull(preview,
                intArrayOf(frame.width, frame.height, frame.surfaceWidth, frame.surfaceHeight),
                panes.size, rectangles, modes, edits, Edit.NATIVE_LENGTH.toLong(), positions, cull.focused)
        }, "Could not draw the photo comparison.")
    }

    @Volatile var textureLimit = 0
        private set

    private fun uploadHealing(preview: Pointer, index: Int, patch: HealingPatch?): Boolean = nativeCall {
        if (patch != null) {
            patch.apply(preview, index)
        } else {
            checkNative(nativeImages.preview_apply_healing(preview, index, null), "Could not clear the healing preview.")
            true
        }
    }

    private fun runViewport(window: Pointer, clipWindow: Pointer) {
        startupTrace("Vulkan initialization started")
        val preview = nativeCall("preview.create") { nativeImages.preview_create_v2(window, clipWindow, Luts.handle) }
            ?: error(nativeImages.image_error()?.takeIf { it.isNotBlank() } ?: "Could not initialize the Vulkan viewport.")
        startupTrace("Vulkan initialized")
        textureLimit = nativeCall { nativeImages.preview_texture_limit(preview) }
        val trace = System.getenv("RAPIDRAW_COMPOSE_TRACE") != null
        val scopeDeviceActive = AtomicBoolean(true)
        try {
            val name = nativeCall { nativeImages.preview_adapter_name(preview).getString(0, "UTF-8") }
            EventQueue.invokeLater { if (!closing) adapterName = name.takeIf(String::isNotBlank) }
            var uploaded: PreviewImage? = null
            var uploadedDenoised: DenoisedPreview? = null
            var healingUploaded: HealingPatch? = null
            var healingDirty = false
            var masksUploaded: Pair<List<LocalMask>, Int?>? = null
            var cameraUploaded: PreviewPixels? = null
            var cullGeneration: Long? = null
            val cullUploaded = arrayOfNulls<PreviewImage>(maxComparisonPhotos)
            val cullHealingUploaded = arrayOfNulls<HealingPatch>(maxComparisonPhotos)
            val cullMasksUploaded = arrayOfNulls<List<LocalMask>>(maxComparisonPhotos)
            var lastHistogram: HistogramRequest? = null
            var lastScope: ScopeTicket? = null
            var drawn: Frame? = null
            var appliedModalDim = 0f
            var initializedFrame = false
            var photoPresented = false
            var previewPresented = false
            fun recordPresentation(hasPhoto: Boolean, hasContent: Boolean = hasPhoto) {
                if (!initializedFrame) {
                    initializedFrame = true
                    startupTrace("First Vulkan frame")
                    EventQueue.invokeLater {
                        if (!closing) {
                            status = null
                            onFailure(null)
                        }
                    }
                }
                if (!photoPresented && hasPhoto) {
                    photoPresented = true
                    startupTrace("First photo frame")
                    EventQueue.invokeLater { failedStarts = 0 }
                }
                if (windows && !previewPresented && hasContent) {
                    previewPresented = true
                    EventQueue.invokeLater {
                        if (!closing) {
                            frameReady = true
                            setVisible(editorVisible)
                            startupTrace("Vulkan surface shown")
                        }
                    }
                }
            }
            runBlocking {
                val histogramRequests = Channel<HistogramRequest>(Channel.CONFLATED)
                val scopeRequests = Channel<ScopeTicket>(Channel.CONFLATED)
                val scopeAnalytics = launch {
                    try {
                        for (ticket in scopeRequests) {
                            val sample = ticket.request
                            if (latestScope.get() != ticket || cullGeneration != null || sample.image !== uploaded ||
                                sample.denoised !== uploadedDenoised || sample.healing !== healingUploaded ||
                                sample.masks != masksUploaded?.first ||
                                (sample.comparison.camera && sample.camera !== cameraUploaded)) continue
                            val counters = DoubleArray(3)
                            Memory(PhotoScope.BYTES.toLong()).use { output ->
                                checkNative(nativeCall {
                                    nativeImages.preview_start_scope(preview, sample.edit.native(), Edit.NATIVE_LENGTH.toLong(),
                                        sample.image.mode, sample.comparison.code, sample.selection.kind.code, sample.mask ?: -1)
                                }, "Could not start the scope.")
                                var status = nativeCall { nativeImages.preview_poll_scope(preview, output, output.size(), counters) }
                                while (status == 0) {
                                    delay(8)
                                    status = nativeCall { nativeImages.preview_poll_scope(preview, output, output.size(), counters) }
                                }
                                checkNative(status - 1, "Could not read the scope.")
                                if (latestScope.get() == ticket) {
                                    val result = PhotoScope(sample.selection, sample.mask,
                                        output.getByteArray(0, PhotoScope.BYTES), counters[0].toLong(),
                                        counters[1].toInt(), counters[2])
                                    EventQueue.invokeLater {
                                        if (!closing && scopeDeviceActive.get() && latestScope.get() == ticket) {
                                            scope = result
                                            if (scopeProbe != null) {
                                                System.err.println("Live scope ${sample.selection.kind}: photo=${sample.photo?.name} " +
                                                    "generation=${ticket.generation} mask=${sample.mask} exposure=${sample.edit.exposure} " +
                                                    "viewport=${sample.width}x${sample.height} " +
                                                    "bytes=${result.readbackBytes} valid=${result.validPixels} covered=${result.coveredPixels} " +
                                                    "rgba=${result.rgba.contentHashCode()}")
                                            }
                                        }
                                    }
                                } else if (scopeProbe != null) {
                                    System.err.println("Live scope result discarded after a newer viewport request")
                                }
                            }
                            delay(75)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        System.err.println("Preview scopes failed: ${failure.message}")
                    }
                }
                val analytics = launch {
                    try {
                        for (sample in histogramRequests) {
                            if (cullGeneration != null || sample.image !== uploaded || sample.denoised !== uploadedDenoised ||
                                sample.healing !== healingUploaded ||
                                sample.masks != masksUploaded?.first ||
                                (sample.comparison.camera && cameraUploaded == null)) continue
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
                                if (!closing && state.image === sample.image && state.denoised === sample.denoised && state.edit == sample.edit &&
                                    state.comparison == sample.comparison && healing.patch === sample.healing &&
                                    state.masks == sample.masks) {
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
                frames@ for (signal in wake) {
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
                        uploadedDenoised = null
                        healingDirty = true
                        masksUploaded = null
                        cameraUploaded = null
                    }
                    val filtered = request.state.denoised
                    if (filtered !== uploadedDenoised) {
                        if (filtered == null) {
                            checkNative(nativeCall { nativeImages.preview_upload_bm3d(preview, null) },
                                "Could not restore the original preview.")
                        } else if (filtered.withFrame { frame ->
                            checkNative(nativeCall { nativeImages.preview_upload_bm3d(preview, frame) },
                                "Could not upload the BM3D preview.")
                        } == null) continue
                        uploadedDenoised = filtered
                        healingDirty = true
                        masksUploaded = null
                    }
                    val cull = request.state.cull
                    if (cull?.generation != cullGeneration) {
                        if (cullGeneration != null) nativeCall { nativeImages.preview_clear_cull(preview) }
                        cullUploaded.fill(null)
                        cullHealingUploaded.fill(null)
                        cullMasksUploaded.fill(null)
                        cullGeneration = cull?.generation
                    }
                    if (cull != null) for ((index, entry) in cull.previews.withIndex()) {
                        val source = entry.image ?: continue
                        if (source === cullUploaded[index]) continue
                        when (source) {
                            is DevelopedRaw -> if (!nativeCall { source.upload(preview, cullIndex = index) }) continue@frames
                            is PreviewPixels -> checkNative(nativeCall {
                                nativeImages.preview_upload_cull_raster(preview, index, source.width, source.height,
                                    source.rgba, source.rgba.size)
                            }, "Could not upload the comparison photo.")
                        }
                        cullUploaded[index] = source
                        cullHealingUploaded[index] = null
                        cullMasksUploaded[index] = null
                    }
                    val camera = request.state.camera
                    if (camera != null && camera !== cameraUploaded) {
                        checkNative(nativeCall {
                            nativeImages.preview_upload_camera(preview, camera.width, camera.height, camera.rgba, camera.rgba.size)
                        }, "Could not upload the camera JPEG.")
                        cameraUploaded = camera
                    }
                    val frame = pending.get()?.takeIf { latest ->
                        val latestCull = latest.state.cull
                        latest.state.image === image && latest.state.denoised === uploadedDenoised &&
                            latestCull?.generation == cullGeneration &&
                            (latestCull == null || latestCull.previews.withIndex().all { (index, entry) ->
                                entry.image === cullUploaded[index]
                            })
                    } ?: continue
                    if (frame.state.comparison.camera && frame.state.camera !== cameraUploaded) continue
                    if (frame === drawn) continue
                    if (frame.modalDim != appliedModalDim) {
                        nativeImages.preview_set_modal_dim(preview, frame.modalDim)
                        appliedModalDim = frame.modalDim
                    }
                    val view = frame.state
                    val available = Point(frame.width.toFloat(), frame.height.toFloat())
                    val viewedCull = view.cull
                    if (viewedCull != null) {
                        lastScope = null
                        for ((index, entry) in viewedCull.previews.withIndex()) {
                            if (entry.image == null) continue
                            val patch = frame.cullHealing[index]
                            if (patch !== cullHealingUploaded[index]) {
                                if (!uploadHealing(preview, index, patch)) continue@frames
                                cullHealingUploaded[index] = patch
                            }
                            if (entry.recipe.masks != cullMasksUploaded[index]) {
                                uploadMasks(preview, index, entry.recipe.masks, null)
                                cullMasksUploaded[index] = entry.recipe.masks
                            }
                        }
                        drawCull(preview, frame, viewedCull, available)
                        if (!presented(preview)) continue
                        recordPresentation(viewedCull.previews.any { it.image != null })
                        drawn = frame
                        lastHistogram = null
                        continue
                    }
                    if (image != null && (healingDirty || frame.healing !== healingUploaded)) {
                        if (!uploadHealing(preview, -1, frame.healing)) continue
                        healingUploaded = frame.healing
                        healingDirty = false
                    }
                    val masks = view.masks to view.maskOverlay
                    if (image != null && masks != masksUploaded) {
                        val previous = masksUploaded?.first
                        if (view.masks.isNotEmpty() && previous?.size == view.masks.size &&
                            view.masks.indices.all { view.masks[it].sharesGeometry(previous[it]) }
                        ) {
                            val values = FloatArray(view.masks.size * 8)
                            val ranges = FloatArray(values.size)
                            view.masks.forEachIndexed { index, mask ->
                                mask.writeParameters(values, index * 8)
                                mask.ranges.writeParameters(ranges, index * 8)
                            }
                            checkNative(nativeCall {
                                nativeImages.preview_set_local_parameters_v2(preview, values, ranges, view.masks.size.toLong(), view.maskOverlay ?: -1)
                            }, "Could not update local mask controls.")
                        } else {
                            uploadMasks(preview, -1, view.masks, view.maskOverlay)
                        }
                        masksUploaded = masks
                    }
                    val area = view.edit.crop.oriented(view.edit.quarterTurns).takeIf { view.cropping && !view.drawingPerspective }
                    val left = panes(view, available).first()
                    val geometry = placement(left.view, left.available)
                    val transform = bounded(view, available, view.transform)
                    val bounds = view.comparison.axis?.let { axis ->
                        geometry?.let { splitBounds(view, it, available, axis) }
                    }
                    val split = bounds?.let { it.start + view.splitPosition * (it.endInclusive - it.start) } ?: -1f
                    val horizon = frame.maskGuide ?: view.horizon
                    val brush = frame.brush
                    val brushRadius = if (brush != null && geometry != null && image != null && view.brushRadius != null)
                        min(image.width, image.height) * geometry.textureScale * view.brushRadius else 0f
                    val position = floatArrayOf(
                        geometry?.textureScale ?: 0f, transform.panX, transform.panY,
                        area?.left ?: 0f, area?.top ?: 0f, area?.right ?: 0f, area?.bottom ?: 0f,
                        split.roundToInt().toFloat(),
                        brush?.x ?: horizon?.x1 ?: 0f, brush?.y ?: horizon?.y1 ?: 0f,
                        if (brush != null) brushRadius else horizon?.x2 ?: 0f, horizon?.y2 ?: 0f,
                    )
                    checkNative(nativeCall("preview.draw") { nativeImages.preview_draw_v4(
                        preview, frame.width, frame.height, frame.surfaceWidth, frame.surfaceHeight, view.displayedEdit.native(), Edit.NATIVE_LENGTH.toLong(), position,
                        image?.mode ?: if (view.pattern) 1 else 0,
                        view.grid.viewFlag + (if (view.clipping) 2 else 0) +
                            (if (view.drawingPerspective) 4 else 0) + (if (brushRadius > 0f) 8 else 0) +
                            (if (frame.maskGuide == null) 0 else if (view.maskDrawing == MaskKind.Subject) 32 else 16),
                        view.comparison.code,
                    ) }, "Could not draw the Vulkan viewport.")
                    if (!presented(preview)) continue
                    recordPresentation(image != null, image != null || view.pattern)
                    drawn = frame
                    val sample = image?.let { HistogramRequest(it, view.denoised, view.edit, view.comparison, frame.healing, view.masks) }
                    if (sample != null && sample != lastHistogram) histogramRequests.trySend(sample)
                    lastHistogram = sample
                    if (frame.scope != null && frame.scope != lastScope) scopeRequests.trySend(frame.scope)
                    lastScope = frame.scope
                    if (trace && view.edit.exposure != 0f && image is DevelopedRaw) {
                        System.err.println("RAW request-to-submit: ${(System.nanoTime() - frame.queuedAt) / 1_000_000.0} ms")
                    }
                }
                analytics.cancel()
                scopeAnalytics.cancel()
            }
        } finally {
            scopeDeviceActive.set(false)
            nativeCall("preview.destroy") { nativeImages.preview_destroy(preview) }
        }
    }

    private fun uploadMasks(preview: Pointer, index: Int, masks: List<LocalMask>, overlay: Int?) {
        checkNative(nativeCall {
            nativeImages.preview_set_local_masks(preview, index, localWork(HealingRecipe.Empty, masks), overlay ?: -1)
        }, "Could not update local masks in the Vulkan preview.")
    }
}

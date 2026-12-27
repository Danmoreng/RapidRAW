package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.sun.jna.Platform
import java.awt.AWTEvent
import java.awt.Container
import java.awt.Cursor
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent as AwtKeyEvent
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.Locale
import javax.swing.SwingUtilities
import kotlin.io.path.name
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val matte = Color(photoMatteChannel, photoMatteChannel, photoMatteChannel)
internal val dockHandleSize = 14.dp
internal val minimumLibraryWidth = 132.dp
internal fun defaultLibraryWidth(windowWidth: Dp) = (windowWidth * 0.15f).coerceIn(190.dp, 260.dp)
internal fun galleryLibraryWidthLimit(windowWidth: Dp) =
    (windowWidth - 350.dp - dockHandleSize).coerceAtLeast(minimumLibraryWidth)
private val minimumAdjustmentWidth = 146.dp
private val minimumPreviewWidth = 300.dp

@Composable
internal fun EditorScreen(
    state: EditorState,
    viewport: NativeViewport,
    workspace: WorkspaceUi,
    exportUi: ExportUi,
    chooseFolder: () -> Unit,
    chooseLut: () -> Unit,
    chooseExportDestination: (List<Photo>, ExportOptions) -> Unit,
    relinkCatalog: (CatalogRoot) -> Unit,
    backupCatalog: () -> Unit,
    restoreCatalog: () -> Unit,
    chooseCatalogueDirectory: (String) -> Unit,
    chooseModel: () -> Unit,
    toggleFullscreen: () -> Unit,
    onFrameDrawn: () -> Unit,
) {
    IslandsTheme(showEditedBadges = workspace.layout.showEditedBadges) {
        val colors = MaterialTheme.colorScheme
        val photoContext = LocalPhotoContext.current
        val showExport = {
            photoContext.dismiss()
            exportUi.open()
        }
        val shortcutFocus = LocalShortcutFocus.current
        val screenState = rememberSaveableStateHolder()
        val keyboardFocus = remember { FocusRequester() }
        val sliderValueFocus = remember { mutableStateOf<FocusRequester?>(null) }
        LaunchedEffect(state.photoFocusRequest) { keyboardFocus.requestFocus() }
        val contextHidden = state.settingsVisible || state.photoFullscreen || state.reviewingSeries ||
            (!state.libraryVisible && state.cullPhotos == null && DockPanel.Library in workspace.layout.hiddenDocks)
        LaunchedEffect(contextHidden, state.cropping) {
            if ((contextHidden || state.cropping) && photoContext.sidebarRequest != null) photoContext.dismiss()
        }
        LaunchedEffect(Unit) {
            if (!state.pattern) {
                state.catalogue.refreshAlbums()
                state.refreshCatalogRoots()
                state.refreshNamedCatalogues()
            }
        }
        Column(
            modifier = Modifier.fillMaxSize().background(if (state.photoFullscreen) matte else colors.background)
                .drawWithContent {
                    drawContent()
                    onFrameDrawn()
                }
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && it.key == Key.Escape && photoContext.sidebarRequest != null) {
                        photoContext.dismiss()
                        return@onPreviewKeyEvent true
                    }
                    if (sliderValueFocus.value != null || shortcutFocus.editingText || it.type != KeyEventType.KeyDown) {
                        return@onPreviewKeyEvent false
                    }
                    val key = it.key
                    val rating = EditorShortcuts.Rating.indexOfFirst { shortcut -> shortcut.matches(it) }
                    when {
                        state.photoFullscreen && key == Key.Escape -> toggleFullscreen()
                        state.settingsVisible && key == Key.Escape -> state.showSettings(false)
                        state.settingsVisible -> return@onPreviewKeyEvent false
                        state.reviewingSeries && key == Key.Escape -> state.endSeries()
                        state.reviewingSeries -> return@onPreviewKeyEvent false
                        EditorShortcuts.Trash.matches(it) && !state.photoFullscreen && !state.cropping &&
                            !state.healingBrush && state.maskTool == null && state.cullPhotos == null -> photoContext.trash()
                        workspace.browsePresets && key == Key.Escape -> workspace.closePresets()
                        workspace.layout.libraryPage == LibraryPage.Export && key == Key.Escape -> exportUi.close()
                        state.cullPhotos != null && key == Key.Escape -> state.endCulling()
                        state.cropping && key == Key.Escape -> state.cancelCrop()
                        state.healingBrush && key == Key.Escape -> state.finishHealing()
                        (state.maskTool != null || state.selectedMask != null) && key == Key.Escape -> state.finishMasks()
                        state.pickingWhiteBalance && key == Key.Escape -> state.toggleWhiteBalancePicker()
                        state.cropping && key == Key.Enter -> state.applyCrop()
                        state.comparison != Comparison.Off && key == Key.Escape -> state.selectComparison(Comparison.Off)
                        !state.libraryVisible && !state.pattern && key == Key.Escape && state.folder != null ->
                            state.showLibrary(true)
                        key == Key.PageUp && state.canStep(-1) &&
                            (!state.libraryVisible || !state.usesCatalogueResults && !state.semantic.visible) -> state.step(-1)
                        key == Key.PageDown && state.canStep(1) &&
                            (!state.libraryVisible || !state.usesCatalogueResults && !state.semantic.visible) -> state.step(1)
                        !state.libraryVisible && state.cullPhotos == null && !state.cropping &&
                            it.isAltPressed && !it.isCtrlPressed && !it.isMetaPressed && !it.isShiftPressed &&
                            key in listOf(Key.DirectionLeft, Key.DirectionRight) -> {
                            val direction = if (key == Key.DirectionLeft) -1 else 1
                            if (state.canStep(direction)) state.step(direction)
                        }
                        !state.libraryVisible && state.cullPhotos == null && !state.cropping &&
                            state.session != null && rating >= 0 -> state.rate(rating, workspace.layout.advanceAfterRating)
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                }
                .onKeyEvent {
                    if (shortcutFocus.editingText || sliderValueFocus.value != null || state.settingsVisible || state.reviewingSeries ||
                        it.type != KeyEventType.KeyDown || it.isAltPressed ||
                        it.isMetaPressed || it.isShiftPressed) return@onKeyEvent false
                    if (state.libraryVisible && EditorShortcuts.SelectAll.matches(it)) {
                        if (state.semantic.visible) return@onKeyEvent false
                        if (state.usesCatalogueResults) state.catalogue.selectAllLoaded()
                        else state.selectAllInGrid()
                        return@onKeyEvent true
                    }
                    if (it.isCtrlPressed) return@onKeyEvent false
                    if (EditorShortcuts.Export.matches(it) && !state.photoFullscreen && state.canExport) {
                        showExport()
                        return@onKeyEvent true
                    }
                    val direction = when (it.key) {
                        Key.DirectionLeft -> -1
                        Key.DirectionRight -> 1
                        else -> return@onKeyEvent false
                    }
                    val culling = state.cullPhotos
                    if (culling != null) {
                        state.focusCull((state.focusedCull + direction).coerceIn(culling.indices))
                        return@onKeyEvent true
                    }
                    if (state.libraryVisible && (state.usesCatalogueResults || state.semantic.visible)) {
                        return@onKeyEvent false
                    }
                    if (!state.canStep(direction)) return@onKeyEvent false
                    state.step(direction)
                    true
                }
                .focusRequester(keyboardFocus).focusable(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val culling = state.cullPhotos
            val cullHasSidebar = workspace.layout.libraryPage == LibraryPage.Export || photoContext.sidebarRequest != null
            val area = Modifier.weight(1f).fillMaxWidth()
            val showSettings = { state.showSettings(true) }
            if (state.photoFullscreen) {
                Box(area.onGloballyPositioned { viewport.place(it.boundsInRoot()) })
            } else if (state.settingsVisible) {
                SettingsScreen(state, workspace, viewport.component, viewport.adapterName, area.padding(6.dp), chooseModel, chooseCatalogueDirectory,
                    relinkCatalog, backupCatalog, restoreCatalog) { state.showSettings(false) }
            } else if (culling != null) {
                BoxWithConstraints(area) {
                    val limit = galleryLibraryWidthLimit(maxWidth)
                    val width = (workspace.layout.libraryWidth?.dp ?: defaultLibraryWidth(maxWidth))
                        .coerceIn(minimumLibraryWidth, limit)
                    Row(Modifier.fillMaxSize()) {
                        if (cullHasSidebar) {
                            LibrarySidebar(state, workspace, exportUi, viewport.component,
                                Modifier.width(width).fillMaxHeight(), { culling }, chooseExportDestination) {}
                            DockHandle(DockPanel.Library, workspace, Modifier.width(dockHandleSize).fillMaxHeight(),
                                width, minimumLibraryWidth..limit, allowCollapse = false) { changed ->
                                workspace.update { copy(libraryWidth = changed.value) }
                            }
                        }
                        CullPanel(state, viewport, culling, Modifier.weight(1f).fillMaxHeight().padding(6.dp), showExport)
                    }
                }
            } else if (state.reviewingSeries) {
                SeriesPanel(state, checkNotNull(state.seriesReview), area.padding(6.dp))
            } else if (state.libraryVisible) {
                screenState.SaveableStateProvider("gallery") {
                    PhotoGrid(state, workspace, exportUi, viewport.component, area, chooseFolder,
                        relinkCatalog, backupCatalog, restoreCatalog, showSettings, chooseExportDestination)
                }
            } else {
                screenState.SaveableStateProvider("editor") {
                    CompositionLocalProvider(LocalSliderValueFocus provides sliderValueFocus) {
                        EditorPanels(state, viewport, workspace, exportUi, area, chooseFolder, chooseLut,
                            chooseExportDestination, toggleFullscreen, showSettings)
                    }
                }
            }
        }
        if (!state.photoFullscreen) StatusToast(state, viewport.component)
        PhotoContextConfirmation(state, photoContext)
    }
}

@Composable
private fun EditorCommandBar(
    state: EditorState, viewport: Container, toggleFullscreen: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 2.dp)) {
        val flank = if (maxWidth >= 500.dp) Modifier.width(176.dp) else Modifier
        val compactZoom = maxWidth < 360.dp
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(flank, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!state.pattern) {
                    EditorIconButton(EditorIcon.Gallery, "Back to gallery", { state.showLibrary(true) }, enabled = !state.cropping)
                }
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                PanelTitle(state.selected?.name ?: if (state.pattern) "GPU test pattern" else "Preview",
                    overflow = TextOverflow.MiddleEllipsis)
                (state.pixels ?: state.overview)?.let { pixels ->
                    val status = when {
                        state.overview != null -> "RAW preview · ${pixels.width} × ${pixels.height}"
                        state.showingBrushSource -> state.previewLabel
                        state.cameraLoading -> "Loading camera JPEG…"
                        state.comparison != Comparison.Off -> state.comparisonLabel
                        else -> null
                    }
                    val size = "${pixels.sourceWidth} × ${pixels.sourceHeight}"
                    Text(listOfNotNull(size, status).joinToString(" · "),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(flank, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
                if (!state.pattern) {
                    ComparisonMenu(state, viewport)
                    ZoomMenu(state.viewTransform.zoom, viewport, state::setZoom,
                        iconButton = true, enabled = state.canZoom, showValue = !compactZoom)
                }
                GridMenu(state, viewport)
                EditorIconButton(EditorIcon.Fullscreen,
                    "View photo fullscreen (${EditorShortcuts.Fullscreen.hint}). Press Esc to exit",
                    toggleFullscreen, enabled = state.canShowPhotoFullscreen)
            }
        }
    }
}

@Composable
private fun EditorPanels(
    state: EditorState, viewport: NativeViewport, workspace: WorkspaceUi, exportUi: ExportUi, modifier: Modifier,
    chooseFolder: () -> Unit, chooseLut: () -> Unit, chooseExportDestination: (List<Photo>, ExportOptions) -> Unit,
    toggleFullscreen: () -> Unit,
    showSettings: () -> Unit,
) {
    val libraryOpen = DockPanel.Library !in workspace.layout.hiddenDocks
    val adjustmentsOpen = DockPanel.Adjustments !in workspace.layout.hiddenDocks
    BoxWithConstraints(modifier) {
        val minimumLibrary = if (libraryOpen) minimumLibraryWidth else 0.dp
        val minimumAdjustments = if (adjustmentsOpen) minimumAdjustmentWidth else 0.dp
        val minimumPanelsWidth = minimumLibrary + minimumAdjustments
        val availablePanelsWidth = (maxWidth - minimumPreviewWidth - dockHandleSize * 2)
            .coerceAtLeast(minimumPanelsWidth)
        val defaultLibrary = defaultLibraryWidth(maxWidth)
        val defaultAdjustments = (maxWidth * 0.19f).coerceIn(256.dp, 360.dp)
        val requestedLibrary = workspace.layout.libraryWidth?.dp ?: defaultLibrary
        val requestedAdjustments = workspace.layout.adjustmentWidth?.dp ?: defaultAdjustments
        val extraLibrary = if (libraryOpen) requestedLibrary.coerceAtLeast(minimumLibrary) - minimumLibrary else 0.dp
        val extraAdjustments = if (adjustmentsOpen) requestedAdjustments.coerceAtLeast(minimumAdjustments) - minimumAdjustments else 0.dp
        val requestedExtra = extraLibrary + extraAdjustments
        val availableExtra = availablePanelsWidth - minimumPanelsWidth
        val scale = if (requestedExtra > availableExtra) availableExtra / requestedExtra else 1f
        val libraryWidth = minimumLibrary + extraLibrary * scale
        val adjustmentWidth = minimumAdjustments + extraAdjustments * scale
        val startResize = {
            if (scale < 1f) workspace.update {
                copy(
                    libraryWidth = if (libraryOpen) libraryWidth.value else this.libraryWidth,
                    adjustmentWidth = if (adjustmentsOpen) adjustmentWidth.value else this.adjustmentWidth,
                )
            }
        }
        val handle = Modifier.width(dockHandleSize).fillMaxHeight()

        Row(Modifier.fillMaxSize()) {
            if (libraryOpen) LibraryPanel(state, workspace, exportUi, viewport.component,
                Modifier.width(libraryWidth).fillMaxHeight(), chooseFolder, showSettings, chooseExportDestination)
            val libraryLimit = (availablePanelsWidth - adjustmentWidth).coerceAtLeast(minimumLibraryWidth)
            DockHandle(DockPanel.Library, workspace, handle, libraryWidth, minimumLibraryWidth..libraryLimit, startResize) { width ->
                workspace.update { copy(libraryWidth = width.value) }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().padding(vertical = 6.dp)) {
                val maxFilmstripHeight = (maxHeight * 0.45f)
                    .coerceIn(filmstripHeightRange.start.dp, filmstripHeightRange.endInclusive.dp)
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val context = LocalPhotoContext.current
                    PreviewPanel(state, viewport, Modifier.weight(1f).fillMaxWidth(), {
                        context.dismiss()
                        exportUi.open()
                    }, toggleFullscreen)
                    if (state.folderPhotoCount > 0) FilmstripDock(state, workspace, viewport.component, maxFilmstripHeight)
                }
            }
            val adjustmentLimit = (availablePanelsWidth - libraryWidth).coerceAtLeast(minimumAdjustmentWidth)
            DockHandle(DockPanel.Adjustments, workspace, handle, adjustmentWidth,
                minimumAdjustmentWidth..adjustmentLimit, startResize) { width ->
                workspace.update { copy(adjustmentWidth = width.value) }
            }
            if (adjustmentsOpen) {
                AdjustmentPanel(state, viewport, workspace, Modifier.width(adjustmentWidth).fillMaxHeight(), chooseLut)
            }
        }
    }
}

@Composable
internal fun DockHandle(
    panel: DockPanel, workspace: WorkspaceUi, modifier: Modifier,
    size: Dp, sizeRange: ClosedRange<Dp>, startResize: () -> Unit = {},
    allowCollapse: Boolean = true, resizeTo: (Dp) -> Unit,
) {
    val hidden = allowCollapse && panel in workspace.layout.hiddenDocks
    val bottom = panel == DockPanel.Filmstrip
    val direction = if (panel == DockPanel.Library) 1 else -1
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val dragged by interactions.collectIsDraggedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val focus = remember { FocusRequester() }
    val density = LocalDensity.current
    val cursor = remember(hidden, bottom) {
        PointerIcon(Cursor.getPredefinedCursor(when {
            hidden -> Cursor.HAND_CURSOR
            bottom -> Cursor.N_RESIZE_CURSOR
            else -> Cursor.E_RESIZE_CURSOR
        }))
    }
    var requestedSize by remember { mutableStateOf(size) }
    val drag = rememberDraggableState { pixels ->
        if (!hidden) {
            requestedSize += with(density) { pixels.toDp() } * direction
            resizeTo(requestedSize.coerceIn(sizeRange))
        }
    }

    Box(
        modifier.background(colors.background)
            .semantics {
                contentDescription = "${panel.label} divider"
                if (allowCollapse) {
                    stateDescription = if (hidden) "Collapsed" else "Expanded"
                    onClick(if (hidden) "Show ${panel.label}" else "Hide ${panel.label}") {
                        workspace.toggleDock(panel)
                        true
                    }
                }
            }
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown || it.isAltPressed || it.isCtrlPressed ||
                    it.isMetaPressed || it.isShiftPressed) return@onKeyEvent false
                if (allowCollapse && (it.key == Key.Enter || it.key == Key.Spacebar)) {
                    workspace.toggleDock(panel)
                    return@onKeyEvent true
                }
                if (hidden) return@onKeyEvent false
                val negative = if (bottom) Key.DirectionUp else Key.DirectionLeft
                val positive = if (bottom) Key.DirectionDown else Key.DirectionRight
                val delta = when (it.key) {
                    negative -> (-12).dp
                    positive -> 12.dp
                    else -> return@onKeyEvent false
                }
                startResize()
                resizeTo((size + delta * direction).coerceIn(sizeRange))
                true
            }
            .focusRequester(focus)
            .focusable(interactionSource = interactions)
            .pointerHoverIcon(cursor)
            .hoverable(interactions)
            .pointerInput(panel, workspace, hidden, allowCollapse) {
                detectTapGestures(
                    onTap = {
                        focus.requestFocus()
                        if (hidden) workspace.toggleDock(panel)
                    },
                    onDoubleTap = if (hidden || !allowCollapse) null else { _ ->
                        focus.requestFocus()
                        workspace.toggleDock(panel)
                    },
                )
            }
            .draggable(
                state = drag,
                orientation = if (bottom) Orientation.Vertical else Orientation.Horizontal,
                enabled = !hidden,
                interactionSource = interactions,
                onDragStarted = {
                    requestedSize = size
                    startResize()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        val grip = if (bottom) Modifier.size(35.dp, 2.dp) else Modifier.size(2.dp, 26.dp)
        Box(grip.clip(RoundedCornerShape(1.dp))
            .background(if (hovered || dragged || focused) colors.primary else colors.outline))
    }
}

@Composable
internal fun LibrarySidebar(
    state: EditorState, workspace: WorkspaceUi, exportUi: ExportUi, viewport: Container,
    modifier: Modifier, infoPhotos: () -> List<Photo>,
    chooseExportDestination: (List<Photo>, ExportOptions) -> Unit,
    sources: @Composable ColumnScope.() -> Unit,
) {
    Island(modifier, padding = 7.dp, spacing = 4.dp, shape = RectangleShape) {
        val context = LocalPhotoContext.current
        val request = context.sidebarRequest
        if (!state.pattern) LibraryPagePicker(workspace) { page ->
            context.dismiss()
            exportUi.selectPage(page)
        }
        if (request != null) {
            PhotoContextPanel(state, context, request, viewport, Modifier.fillMaxWidth().weight(1f))
        } else when (if (state.pattern) LibraryPage.Sources else workspace.layout.libraryPage) {
            LibraryPage.Sources -> sources()
            LibraryPage.Info -> PhotoInfoPanel(state, workspace, infoPhotos(), viewport, Modifier.fillMaxWidth().weight(1f))
            LibraryPage.Export -> ExportPanel(state, exportUi, viewport, Modifier.fillMaxWidth().weight(1f), chooseExportDestination)
        }
    }
}

@Composable
private fun StatusToast(state: EditorState, photoViewport: Container) {
    val text = state.notice ?: return
    val margin = with(LocalDensity.current) { 10.dp.roundToPx() }
    val position = remember(margin) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
            ): IntOffset = IntOffset(margin.coerceAtMost((windowSize.width - popupContentSize.width).coerceAtLeast(0)),
                (windowSize.height - popupContentSize.height - margin).coerceAtLeast(0))
        }
    }
    val content: @Composable () -> Unit = {
        val colors = MaterialTheme.colorScheme
        val shape = if (Platform.isWindows()) RectangleShape else RoundedCornerShape(6.dp)
        Row(Modifier.width(264.dp).height(54.dp).clip(shape).background(colors.surfaceVariant)
            .border(1.dp, colors.outline, shape).padding(start = 10.dp, end = 5.dp, top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            val scroll = key(text) { rememberScrollState() }
            Text(text, Modifier.weight(1f).verticalScroll(scroll).semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.onSurface, style = MaterialTheme.typography.bodySmall)
            EditorIconButton(EditorIcon.Cancel, "Dismiss status message", state::dismissNotice, iconSize = 14.dp)
        }
    }
    if (Platform.isWindows()) {
        WindowsEditorPopup(photoViewport, position, state::dismissNotice, focusable = false, content = content)
    } else {
        Popup(popupPositionProvider = position, properties = PopupProperties(focusable = false,
            dismissOnBackPress = false, dismissOnClickOutside = false), content = content)
    }
}

@Composable
private fun LibraryPanel(
    state: EditorState, workspace: WorkspaceUi, exportUi: ExportUi, photoViewport: Container, modifier: Modifier,
    chooseFolder: () -> Unit, showSettings: () -> Unit,
    chooseExportDestination: (List<Photo>, ExportOptions) -> Unit,
) {
    LibrarySidebar(state, workspace, exportUi, photoViewport, modifier,
        { state.markedPhotos.ifEmpty { listOfNotNull(state.selected) } }, chooseExportDestination) {
        if (state.pattern) Action("Open folder…", chooseFolder)
        else SourcesPanel(state, workspace, photoViewport, chooseFolder, Modifier.fillMaxWidth(), showSettings, compact = true)
        val folder = state.folder
        if (folder == null) {
            return@LibrarySidebar
        }
        val colors = MaterialTheme.colorScheme
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                .background(colors.surfaceVariant).padding(horizontal = 7.dp, vertical = 4.dp),
        ) {
            Text(folder.name.ifBlank { folder.toString() }, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Detail(when {
                state.photos.size != state.folderPhotoCount -> "${state.photos.size} / ${state.folderPhotoCount} photos"
                state.photos.size == 1 -> "1 photo"
                else -> "${state.photos.size} photos"
            })
        }
        if (state.folderPhotoCount > 0) RatingFilter(state, photoViewport)
        val listState = rememberLazyListState()
        val selection = state.selected?.let { "${state.selectedIndex}:${it.id}" }
        var revealedSelection by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(selection) {
            if (selection == revealedSelection) return@LaunchedEffect
            if (state.selectedIndex >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == state.selectedIndex }) {
                listState.scrollToItem(state.selectedIndex)
            }
            revealedSelection = selection
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(end = 11.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                itemsIndexed(state.photos, key = { _, photo -> photo.id }) { index, photo ->
                    val selected = index == state.selectedIndex
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp))
                            .background(if (selected) colors.primary.copy(alpha = 0.15f) else Color.Transparent)
                            .selectable(selected, role = Role.Tab, onClick = { state.select(index) })
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val marked = photo.id in state.marked
                        CompactCheckMark(marked, Modifier
                            .toggleable(marked, role = Role.Checkbox, onValueChange = { state.mark(photo) })
                            .semantics { contentDescription = if (marked) "Remove from export selection" else "Mark for export" })
                        Text(
                            photo.path.name, modifier = Modifier.weight(1f), color = colors.onSurface,
                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        ColorLabelDot(state.organizationOf(photo).color)
                        FlagBadge(state.flagOf(photo))
                        val rating = state.ratingOf(photo)
                        if (rating > 0) Detail("$rating★", numeric = true)
                        Text(if (photo.id.copy > 0) "VC ${photo.id.copy}" else photo.format.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) colors.primary else colors.onSurfaceVariant)
                    }
                }
            }
            if (listState.canScrollBackward || listState.canScrollForward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        .semantics { contentDescription = "Photo list scroll bar" },
                    style = LocalScrollbarStyle.current.copy(
                        thickness = 8.dp, shape = RoundedCornerShape(4.dp),
                        unhoverColor = colors.outline.copy(alpha = 0.65f), hoverColor = colors.primary,
                    ),
                )
            }
        }
    }
}

@Composable
internal fun RatingFilter(state: EditorState, photoViewport: Container) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val minimum = state.minimumRating
        val label = if (minimum == 0) "All ratings" else "$minimum★ and up"
        Action("$label ▾", { expanded = true }, description = "Rating filter, $label")
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier.width(112.dp)) {
            for (rating in 0..5) {
                EditorDropdownItem(if (rating == 0) "All ratings" else "$rating★ and up", minimum == rating) {
                    state.filterByRating(rating)
                    expanded = false
                }
            }
        }
    }
}

@Composable
private fun PreviewPanel(
    state: EditorState, viewport: NativeViewport, modifier: Modifier, showExport: () -> Unit,
    toggleFullscreen: () -> Unit,
) {
    DisposableEffect(viewport) { onDispose(viewport::dismissContextMenu) }
    Island(modifier, padding = 5.dp, spacing = 2.dp) {
        val message = viewport.status ?: state.gpuError ?: state.message
        EditorCommandBar(state, viewport.component, toggleFullscreen)
        message?.let { Detail(it, error = viewport.status == null && state.gpuError != null) }
        if (viewport.canRetry) Action("Retry preview", viewport::retry)
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 3.dp).background(matte)
                .onGloballyPositioned { viewport.place(it.boundsInRoot()) },
        ) {
            viewport.contextMenuAnchor?.let { anchor ->
                val transform = viewport.component.graphicsConfiguration?.defaultTransform
                val offset = IntOffset((anchor.x * (transform?.scaleX ?: 1.0)).toInt(),
                    (anchor.y * (transform?.scaleY ?: 1.0)).toInt())
                Box(Modifier.absoluteOffset { offset }) {
                    PreviewContextMenu(state, viewport, showExport)
                }
            }
        }
    }
}

@Composable
private fun PreviewContextMenu(state: EditorState, viewport: NativeViewport, showExport: () -> Unit) {
    val context = LocalPhotoContext.current
    val editItems = state.selected?.let { context.editItems(it, listOf(it)) }.orEmpty()
    EditorDropdown(true, viewport::dismissContextMenu, viewport.component, Modifier.width(196.dp)) {
        EditorDropdownItem("Fit", state.viewTransform.zoom == 0f, shortcut = EditorShortcuts.Fit) {
            viewport.dismissContextMenu()
            state.setZoom(0f)
        }
        EditorDropdownItem("100%", state.viewTransform.zoom == 1f, shortcut = EditorShortcuts.Zoom100) {
            viewport.dismissContextMenu()
            state.setZoom(1f)
        }
        if (state.canCompare) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            for (view in listOf(Comparison.Off, Comparison.Before, Comparison.Camera)) {
                if (view.camera && !state.hasCameraComparison) continue
                val selected = state.comparison == view ||
                    view == Comparison.Camera && state.comparison.camera ||
                    view == Comparison.Before && state.comparison != Comparison.Off && !state.comparison.camera
                EditorDropdownItem(view.label, selected) {
                    viewport.dismissContextMenu()
                    state.selectComparison(view)
                }
            }
        }
        if (editItems.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            for (item in editItems) {
                EditorDropdownItem(item.label, selected = false) {
                    viewport.dismissContextMenu()
                    item.onClick()
                }
            }
        }
        if (state.canExport) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            EditorDropdownItem("Export…", false, shortcut = EditorShortcuts.Export) {
                viewport.dismissContextMenu()
                showExport()
            }
        }
        if (state.trashTargets().isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            EditorDropdownItem("Move to trash…", false, shortcut = EditorShortcuts.Trash) {
                viewport.dismissContextMenu()
                context.trash()
            }
        }
    }
}

@Composable
private fun FilmstripRating(state: EditorState, photo: Photo, advanceAfterRating: Boolean) {
    val context = LocalPhotoContext.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val rating = state.ratingOf(photo)
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            for (number in 1..5) {
                EditorIconButton(
                    EditorIcon.Star,
                    if (rating == number) "Clear rating" else if (number == 1) "Rate 1 star" else "Rate $number stars",
                    { state.rate(if (rating == number) 0 else number, advanceAfterRating) },
                    enabled = state.session != null && !state.cropping,
                    selected = number <= rating,
                )
            }
        }
        val flag = state.flagOf(photo)
        for (choice in listOf(PhotoFlag.Pick, PhotoFlag.Reject)) {
            val active = flag == choice
            val label = if (choice == PhotoFlag.Pick) "Pick" else "Reject"
            EditorIconButton(
                if (choice == PhotoFlag.Pick) EditorIcon.Pick else EditorIcon.Reject,
                if (active) "Clear ${label.lowercase(Locale.ROOT)} flag" else label,
                { state.flagPhotos(listOf(photo.id), if (active) PhotoFlag.None else choice) },
                enabled = state.canApplyEdits && !state.cropping,
                selected = active,
            )
        }
        if (photo.id.copy == 0) {
            EditorIconButton(EditorIcon.Trash, "Move to trash… (${EditorShortcuts.Trash.hint})",
                { context.trash(photo) }, enabled = state.trashTargets(photo).isNotEmpty())
        }
    }
}

@Composable
private fun EditHistory(state: EditorState, session: EditSession, viewport: Container) {
    var expanded by remember(session) { mutableStateOf(false) }
    Box {
        EditorIconButton(EditorIcon.History, "Edit history", { expanded = true },
            enabled = session.history.size > 1 && !state.cropping, selected = expanded)
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(252.dp)) {
            for (index in session.history.indices.reversed()) {
                val step = session.history[index]
                EditorDropdownItem(step.label, selected = index == session.historyIndex, showFullLabel = true) {
                    expanded = false
                    state.jumpToEdit(index)
                }
            }
        }
    }
}

@Composable
private fun CustomCropAspectFields(initial: CropAspect, select: (CropAspect) -> Unit) {
    val parts = initial.label.split(':')
    var width by remember(initial) { mutableStateOf(parts.first().takeIf { initial.code > 0f }.orEmpty()) }
    var height by remember(initial) { mutableStateOf(parts.getOrElse(1) { "1" }) }
    val ratio = CropAspect.custom(width, height)
    val submit: () -> Unit = { if (ratio != null) select(ratio) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        CropNumberField("Width ratio", width, { width = it }, Modifier.weight(1f), submit)
        CropNumberField("Height ratio", height, { height = it }, Modifier.weight(1f), submit)
    }
    Action("Set ratio", submit, enabled = ratio != null)
}

@Composable
private fun CropDimensionFields(state: EditorState) {
    val current = state.cropPixelDimensions() ?: return
    var width by remember(current) { mutableStateOf(current.first.toString()) }
    var height by remember(current) { mutableStateOf(current.second.toString()) }
    val w = width.toIntOrNull()
    val h = height.toIntOrNull()
    val valid = w != null && h != null && state.isValidCropSize(w, h)
    val changed = w != current.first || h != current.second
    val submit = { if (valid && changed) state.changeCropDimensions(w, h) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        CropNumberField("Width (px)", width, { if (it.all(Char::isDigit)) width = it },
            Modifier.weight(1f), submit)
        CropNumberField("Height (px)", height, { if (it.all(Char::isDigit)) height = it },
            Modifier.weight(1f), submit)
    }
    Action("Set size", submit, enabled = valid && changed)
    if (!valid && w != null && h != null) {
        state.cropImageDimensions()?.let { (imageWidth, imageHeight) ->
            Detail("Choose a size within ${imageWidth} × ${imageHeight} px.", error = true)
        }
    }
}

@Composable
private fun CropNumberField(
    label: String, value: String, change: (String) -> Unit, modifier: Modifier, submit: () -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Detail(label)
        CompactTextField(value, change, label, Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                submit()
                true
            } else false
        }, placeholder = "")
    }
}

@Composable
private fun ComparisonMenu(state: EditorState, photoViewport: Container) {
    var expanded by remember(state.selected?.id) { mutableStateOf(false) }
    Box {
        EditorIconButton(EditorIcon.Compare, "Comparison modes (B toggles Before/After)", { expanded = !expanded },
            enabled = state.canCompare, selected = expanded || state.comparison != Comparison.Off)
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier) {
            for (option in Comparison.entries) {
                if (option.camera && !state.hasCameraComparison) continue
                EditorDropdownItem(option.label, selected = state.comparison == option) {
                    expanded = false
                    state.selectComparison(option)
                }
            }
        }
    }
}

@Composable
private fun GridMenu(state: EditorState, photoViewport: Container) {
    val grid = state.compositionGrid
    val enabled = !state.drawingPerspective && (state.canZoom || state.canAdjust || state.cropping)
    var expanded by remember(state.cropping, state.selected?.id, enabled) { mutableStateOf(false) }
    Box {
        EditorIconButton(EditorIcon.Grid, "Composition grid, ${grid.label}", { expanded = !expanded },
            enabled = enabled, selected = expanded || grid != CompositionGrid.None)
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier.width(196.dp)) {
            for (option in CompositionGrid.entries) {
                EditorDropdownItem(option.label, selected = grid == option) {
                    expanded = false
                    state.selectGrid(option)
                }
            }
        }
    }
}

@Composable
private fun ZoomMenu(
    zoom: Float, photoViewport: Container, setZoom: (Float) -> Unit, iconButton: Boolean = false,
    enabled: Boolean = true, showValue: Boolean = true,
) {
    val percent = String.format(Locale.ROOT, "%.1f", zoom * 100f).removeSuffix(".0")
    val label = if (zoom == 0f) "Fit" else "$percent%"
    var expanded by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    val close = {
        expanded = false
        custom = false
    }
    Box {
        if (iconButton) {
            EditorIconButton(EditorIcon.Zoom, "Zoom presets, current $label", { expanded = true },
                enabled = enabled, selected = expanded, value = label.takeIf { showValue })
        } else {
            Action("$label ▾", { expanded = true }, enabled = enabled, selected = expanded, description = "Zoom presets, current $label")
        }
        // Windows sizes the owned popup when it opens, before the custom field is shown.
        val menuWidth = if (custom || Platform.isWindows()) 164.dp else 98.dp
        EditorDropdown(expanded, close, photoViewport, Modifier.width(menuWidth)) {
            if (custom) {
                var input by remember { mutableStateOf(percent.takeIf { zoom > 0f }.orEmpty()) }
                val value = input.trim().removeSuffix("%").trim().replace(',', '.').toFloatOrNull()
                    ?.takeIf { it in 5f..200f }
                val focus = remember { FocusRequester() }
                val accept = {
                    if (value != null) {
                        setZoom(value / 100f)
                        close()
                    }
                }
                CompactTextField(input, { input = it }, "Zoom (%)", Modifier.fillMaxWidth().focusRequester(focus)
                    .onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown && it.key == Key.Enter && value != null) {
                            accept()
                            true
                        } else false
                    }, placeholder = "5–200%")
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Action("Set zoom", accept, enabled = value != null, primary = true)
                    Action("Back", { custom = false })
                }
                LaunchedEffect(Unit) { focus.requestFocus() }
            } else {
                for ((name, scale) in listOf("Fit" to 0f, "25%" to 0.25f, "50%" to 0.5f, "100%" to 1f)) {
                    EditorDropdownItem(name, selected = zoom == scale) {
                        setZoom(scale)
                        close()
                    }
                }
                EditorDropdownItem("Custom…", selected = false) { custom = true }
            }
        }
    }
}

@Composable
private fun CullPanel(
    state: EditorState, viewport: NativeViewport, photos: List<Photo>, modifier: Modifier,
    showExport: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val photo = photos[state.focusedCull]
    Island(modifier, padding = 5.dp, spacing = 4.dp) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Action("←", { state.endCulling() }, description = if (state.seriesReview == null) "Back to gallery" else "Back to series")
            PanelTitle("Compare ${photos.size} photos", Modifier.weight(1f))
            Action("Original frame", { state.useComparisonCrops(false) }, selected = !state.useComparisonCrops,
                description = "Compare full frames without the saved crops")
            Action("Cropped", { state.useComparisonCrops(true) }, selected = state.useComparisonCrops,
                description = "Compare each photo with its saved crop")
            Action("Save all", state::saveAll, enabled = state.canSaveAll)
            Action("Export…", showExport, enabled = state.canExport)
            if (state.canZoomCull) {
                ZoomMenu(state.viewTransform.zoom, viewport.component, state::setZoom)
                Action("100%", { state.setZoom(1f) }, selected = state.viewTransform.zoom == 1f)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(matte)
            .onGloballyPositioned { viewport.place(it.boundsInRoot()) })
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((index, item) in photos.withIndex()) {
                val selected = index == state.focusedCull
                val shape = RoundedCornerShape(5.dp)
                Row(
                    Modifier.weight(1f).height(25.dp).clip(shape)
                        .background(if (selected) colors.primary.copy(alpha = 0.14f) else colors.surfaceVariant)
                        .selectable(selected, role = Role.Tab, onClick = { state.focusCull(index) })
                        .padding(horizontal = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ColorLabelDot(state.organizationOf(item).color)
                    Text(item.name, Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    FlagBadge(state.flagOf(item))
                    state.cullBadge(item)?.let { Detail(it) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val flag = state.flagOf(photo)
            val flagsEnabled = !state.applyingEdits
            Action("Pick", { state.flagPhotos(listOf(photo.id), if (flag == PhotoFlag.Pick) PhotoFlag.None else PhotoFlag.Pick) },
                enabled = flagsEnabled, selected = flag == PhotoFlag.Pick)
            Action("Reject", { state.flagPhotos(listOf(photo.id), if (flag == PhotoFlag.Reject) PhotoFlag.None else PhotoFlag.Reject) },
                enabled = flagsEnabled, selected = flag == PhotoFlag.Reject)
            Action("Edit photo", { state.endCulling(photo) }, description = "Edit ${photo.name}")
            (state.gpuError ?: state.cullNote(photo))?.let {
                Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = if (state.gpuError != null) colors.error else colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun AdjustmentTools(state: EditorState, session: EditSession, workspace: WorkspaceUi, viewport: Container) {
    FlowRow(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (state.healingBrush) {
                Action("Done", state::finishHealing, primary = true, enabled = !state.findingHealingSource,
                    description = "Finish healing")
            } else {
                EditorIconButton(EditorIcon.Crop, "Crop (${EditorShortcuts.Crop.hint})", state::beginCrop, enabled = state.canAdjust)
                if (state.canHeal) EditorIconButton(EditorIcon.Heal, "Healing brush", state::beginHealing, iconSize = 21.dp)
                if (state.canMask) {
                    EditorIconButton(EditorIcon.Mask, "Local masks (${EditorShortcuts.Masks.hint})", workspace::showMasks,
                        selected = workspace.layout.adjustmentPage == AdjustmentPage.Masks || state.maskTool != null)
                }
                EditorIconButton(EditorIcon.Presets, "Presets (${EditorShortcuts.Presets.hint})", workspace::togglePresets,
                    enabled = state.canPreviewPreset || workspace.browsePresets, selected = workspace.browsePresets)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            EditorIconButton(EditorIcon.Undo, "Undo (Ctrl+Z)", state::undo, enabled = session.canUndo)
            EditorIconButton(EditorIcon.Redo, "Redo (Ctrl+Y)", state::redo, enabled = session.canRedo)
            EditHistory(state, session, viewport)
            ResetEditsButton(state)
        }
    }
}

@Composable
private fun ResetEditsButton(state: EditorState) {
    EditorIconButton(EditorIcon.Reset, "Reset edits", state::reset, enabled = state.canResetEdits)
}

@Composable
private fun CropControls(state: EditorState, workspace: WorkspaceUi, crop: CropDraft) {
    if (state.drawingPerspective) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for (direction in GuideDirection.entries) {
                Action(direction.label, { state.selectGuideDirection(direction) }, selected = state.guideDirection == direction,
                    description = "Draw ${direction.label.lowercase()} guides")
            }
        }
        val hasGuides = state.perspectiveGuides.isNotEmpty()
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Action("Remove last", { state.removePerspectiveGuide(clear = false) }, enabled = hasGuides)
            Action("Clear guides", { state.removePerspectiveGuide(clear = true) }, enabled = hasGuides)
        }
        Detail(if (state.perspectiveGuides.size < 2) "Draw at least two guides" else "${state.perspectiveGuides.size} guides")
    } else {
        var customRatio by remember { mutableStateOf(false) }
        val aspect = crop.aspect.oriented(crop.turns)
        PanelTitle("Aspect ratio")
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((label, preset) in CropAspect.presets) {
                Action(label, { state.changeCropAspect(preset) }, selected = label == aspect.label,
                    description = "Crop aspect $label")
            }
        }
        Action(if (customRatio) "Hide custom ratio" else "Custom ratio…", { customRatio = !customRatio })
        if (customRatio) CustomCropAspectFields(aspect) { ratio ->
            state.changeCropAspect(ratio)
            customRatio = false
        }
        PanelTitle("Dimensions")
        CropDimensionFields(state)
        PanelTitle("Straighten")
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            EditorIconButton(EditorIcon.RotateLeft, "Rotate 90° counterclockwise (${EditorShortcuts.RotateLeft.hint})", { state.rotate(-1) })
            EditorIconButton(EditorIcon.RotateRight, "Rotate 90° clockwise (${EditorShortcuts.RotateRight.hint})", { state.rotate(1) })
            Action("Horizon", state::toggleHorizon, selected = state.drawingHorizon,
                description = if (state.drawingHorizon) "Draw along the horizon or a vertical edge" else "Straighten with a line")
        }
        EditSlider("Straighten", crop.angle, -maximumStraightenAngle..maximumStraightenAngle,
            SliderFormat.Angle, {}, onChanged = state::straighten)
        PanelTitle("Automatic")
        Action(if (state.straightening) "Analyzing…" else "Auto straighten", state::autoStraighten,
            enabled = !state.straightening && state.pixels != null)
        PanelTitle("Perspective")
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Action("Guided perspective…", state::beginPerspective, enabled = state.pixels != null,
                selected = crop.perspective.isNotEmpty(), description = "Guided perspective correction")
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Action("Apply crop and open Optics", {
            state.applyCrop()
            workspace.update {
                copy(adjustmentPage = AdjustmentPage.Optics,
                    expanded = (if (soloAdjustmentGroups) expanded.filterNot { it.page == AdjustmentPage.Optics }.toSet()
                        else expanded) + ToolSection.Lens)
            }
        })
    }
}

@Composable
private fun AdjustmentPanel(
    state: EditorState, viewport: NativeViewport, workspace: WorkspaceUi, modifier: Modifier,
    chooseLut: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Island(modifier, padding = 8.dp, spacing = 6.dp, shape = RectangleShape) {
        val crop = state.cropDraft
        val activeTool = crop != null || state.healingBrush
        val presetsOpen = !activeTool && workspace.browsePresets
        DisposableEffect(workspace) { onDispose(workspace::closePresets) }
        LaunchedEffect(activeTool) { if (activeTool) workspace.closePresets() }
        if (activeTool) {
            PanelTitle(when {
                state.drawingPerspective -> "Guided perspective"
                crop != null -> "Crop"
                else -> "Healing brush"
            })
        } else if (state.folder != null || state.pattern) {
            AdjustmentHistogram(state, viewport.histogram)
        }
        if (crop != null) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (state.drawingPerspective) {
                    EditorIconButton(EditorIcon.Gallery, "Back to crop", state::cancelPerspectiveGuides)
                    Action(if (state.solvingPerspective) "Calculating…" else "Preview correction", state::previewPerspective,
                        primary = true, enabled = !state.solvingPerspective && state.perspectiveGuides.size != 1)
                } else {
                    Action("Cancel", state::cancelCrop, description = "Cancel crop")
                    Action("Apply", state::applyCrop, primary = true, description = "Apply crop")
                }
            }
        } else {
            val session = state.session
            if (session != null) AdjustmentTools(state, session, workspace, viewport.component)
            else if (state.pattern) ResetEditsButton(state)
        }
        if (presetsOpen) PanelTitle("Presets")

        val requestedPage = workspace.layout.adjustmentPage
        val page = if (state.pattern || !state.canAdjust || requestedPage == AdjustmentPage.Masks && !state.canMask) {
            AdjustmentPage.Basic
        } else requestedPage
        if (!activeTool && !presetsOpen && !state.pattern && state.canAdjust) {
            val pages = AdjustmentPage.entries.takeWhile { it != AdjustmentPage.Masks }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val compact = maxWidth < 236.dp
                val tabStyle = MaterialTheme.typography.labelSmall.let {
                    if (maxWidth < 155.dp) it.copy(fontSize = 10.sp, letterSpacing = 0.sp) else it
                }
                SidebarTabs(pages.indexOf(page)) {
                    for (item in pages) {
                        val busy = item == AdjustmentPage.Detail && state.bm3dRunning
                        val label = when {
                            busy -> "${item.label}…"
                            compact && item == AdjustmentPage.Color -> "Color"
                            else -> item.label
                        }
                        Tab(
                            selected = page == item, onClick = {
                                workspace.update {
                                    val groups = if (!busy) expanded else {
                                        (if (soloAdjustmentGroups) expanded.filterNot { it.page == AdjustmentPage.Detail }.toSet()
                                        else expanded) + ToolSection.Bm3d
                                    }
                                    copy(adjustmentPage = item, expanded = groups)
                                }
                            },
                            modifier = Modifier.semantics {
                                contentDescription = if (busy) "Detail adjustments, noise reduction is running"
                                    else item.label
                            },
                        ) {
                            FullLabelTooltip(if (busy) "Detail · noise reduction is running" else item.label) {
                                Text(label, Modifier.padding(vertical = 8.dp),
                                    style = tabStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
        val adjustmentScroll = key(page) { rememberScrollState() }
        val scroll = when {
            activeTool -> key(crop != null, state.drawingPerspective) { rememberScrollState() }
            presetsOpen -> key("Presets") { rememberScrollState() }
            else -> adjustmentScroll
        }
        LaunchedEffect(workspace.masksRequest) {
            if (workspace.masksRequest != 0) adjustmentScroll.scrollTo(0)
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val tools = Modifier.fillMaxSize().padding(end = 7.dp).verticalScroll(scroll)
            if (presetsOpen) {
                Column(tools, verticalArrangement = Arrangement.spacedBy(5.dp)) { PresetsPanel(state) }
            } else key(state.selected?.id) {
                Column(tools, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (crop != null) {
                        CropControls(state, workspace, crop)
                        return@Column
                    }
                    if (state.healingBrush) {
                        HealingControls(state)
                        return@Column
                    }
                    val edit = state.edit
                    val developed = state.pixels as? DevelopedRaw
                    if (state.canAdjust) {
                        when (page) {
                            AdjustmentPage.Basic ->
                                BasicAdjustments(state, viewport.component, developed)
                            AdjustmentPage.Color -> {
                                ColorTools(state, workspace, viewport.component)
                                ToolPanel(ToolSection.Lut, workspace, state) { LutPanel(state, viewport.component, chooseLut) }
                            }
                            AdjustmentPage.Detail -> {
                                ToolPanel(ToolSection.Bm3d, workspace, state) { Bm3dPanel(state) }
                                EditSlider("Sharpening", edit.sharpening, 0f..100f, SliderFormat.Number,
                                    state::finishEdit) { state.changeEdit(state.edit.copy(sharpening = it)) }
                                EditSlider("Sharpening threshold", edit.sharpeningThreshold, 0f..80f,
                                    SliderFormat.Number,
                                    state::finishEdit, defaultValue = defaultSharpeningThreshold) { state.changeEdit(state.edit.copy(sharpeningThreshold = it)) }
                                EditSlider("Luma noise reduction", edit.lumaNoiseReduction, 0f..100f, SliderFormat.Number,
                                    state::finishEdit) { state.changeEdit(state.edit.copy(lumaNoiseReduction = it)) }
                                EditSlider("Color noise reduction", edit.colorNoiseReduction, 0f..100f,
                                    SliderFormat.Number,
                                    state::finishEdit) { state.changeEdit(state.edit.copy(colorNoiseReduction = it)) }
                            }
                            AdjustmentPage.Optics -> {
                                if (developed != null) ToolPanel(ToolSection.Lens, workspace, state) { LensPanel(state, developed.lens) }
                                ToolPanel(ToolSection.ChromaticAberration, workspace, state) {
                                    SignedSlider("Red / Cyan", edit.chromaticAberrationRedCyan, state::finishEdit) {
                                        state.changeEdit(state.edit.copy(chromaticAberrationRedCyan = it))
                                    }
                                    SignedSlider("Blue / Yellow", edit.chromaticAberrationBlueYellow, state::finishEdit) {
                                        state.changeEdit(state.edit.copy(chromaticAberrationBlueYellow = it))
                                    }
                                }
                                ToolPanel(ToolSection.Defringe, workspace, state) {
                                    EditSlider("Purple fringing", edit.defringePurple, 0f..100f,
                                        SliderFormat.Number, state::finishEdit) {
                                        state.changeEdit(state.edit.copy(defringePurple = it))
                                    }
                                    EditSlider("Green fringing", edit.defringeGreen, 0f..100f,
                                        SliderFormat.Number, state::finishEdit) {
                                        state.changeEdit(state.edit.copy(defringeGreen = it))
                                    }
                                }
                            }
                            AdjustmentPage.Masks -> ToolPanel(ToolSection.Masks, workspace, state) {
                                    LocalMasksPanel(state, viewport.component)
                                }
                        }
                    } else {
                        Detail(if (state.camera) "Camera JPEG reference" else "Select a photo to adjust the preview.")
                    }

                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scroll),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                style = LocalScrollbarStyle.current.copy(
                    unhoverColor = colors.outline.copy(alpha = 0.35f),
                    hoverColor = colors.outline,
                    thickness = 5.dp,
                ),
            )
        }
    }
}

@Composable
private fun AdjustmentHistogram(state: EditorState, histogram: PhotoHistogram?) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("Histogram", color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            if (histogram != null) {
                val shadows = String.format(Locale.ROOT, "%.0f%%", histogram.clippedShadows)
                val highlights = String.format(Locale.ROOT, "%.0f%%", histogram.clippedHighlights)
                Box(Modifier.semantics { contentDescription = "Shadows clipped $shadows, highlights clipped $highlights" }) {
                    Detail("$shadows / $highlights", numeric = true)
                }
            }
        }
        HistogramPlot(histogram)
        CompactCheckOption("Clipping overlay", state.clipping, { state.toggleClipping() }, enabled = state.pixels != null)
    }
}

@Composable
private fun LensPanel(state: EditorState, lens: LensInfo) {
    Detail(lens.name.ifBlank { "Lens metadata unavailable" })
    val focal = lens.focal
    val range = lens.range
    if (focal != null) Detail("${millimeters(focal)} mm")
    if (range != null) Detail("Measured ${millimeters(range.start)}–${millimeters(range.endInclusive)} mm")
    val mask = state.edit.lensCorrections
    val available = lens.available
    val active = mask and available
    if (available != 0) lens.calibrationFocal?.let { Detail("Approximation using ${millimeters(it)} mm calibration") }
    if (available == 0) {
        Detail(when {
            range == null -> "No calibrated profile"
            focal == null -> "Focal length unavailable"
            focal !in range -> "Outside the measured range"
            else -> "No calibration for this exposure"
        })
        if (mask != 0) Action("Off", { state.setLensCorrections(0) })
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Action("Off", { state.setLensCorrections(0) }, enabled = active != 0)
            Action("Auto", { state.setLensCorrections(available) }, enabled = active != available)
        }
        for (correction in LensCorrection.entries) {
            if ((available and correction.bit) == 0) continue
            val enabled = active and correction.bit != 0
            CompactCheckOption(correction.label, enabled, { checked ->
                val selected = if (checked) active or correction.bit else active and correction.bit.inv()
                state.setLensCorrections(selected)
            })
            if (enabled) {
                when (correction) {
                    LensCorrection.Distortion -> EditSlider("Distortion amount", state.edit.lensDistortionAdjustment,
                        -100f..100f, SliderFormat.SignedPercent, onFinished = state::finishEdit) {
                        state.changeEdit(state.edit.copy(lensDistortionAdjustment = it))
                    }
                    LensCorrection.Vignetting -> EditSlider("Vignetting amount", state.edit.lensVignettingAdjustment,
                        -100f..100f, SliderFormat.SignedPercent, onFinished = state::finishEdit) {
                        state.changeEdit(state.edit.copy(lensVignettingAdjustment = it))
                    }
                    LensCorrection.ChromaticAberration -> Unit
                }
            }
        }
    }
}

private fun millimeters(value: Float): String = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

@Composable
internal fun EditorDropdown(
    expanded: Boolean,
    onDismiss: () -> Unit,
    photoViewport: Container,
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!expanded) return
    val dismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(photoViewport) {
        // The X11 popup has its own window and can outlive a minimized editor.
        val owner = SwingUtilities.getWindowAncestor(photoViewport)
        val minimize = object : WindowAdapter() {
            override fun windowIconified(event: WindowEvent) = dismiss()
        }
        val hide = object : ComponentAdapter() {
            override fun componentHidden(event: ComponentEvent) = dismiss()
        }
        owner?.addWindowListener(minimize)
        owner?.addComponentListener(hide)
        // On X11 either the popup or the editor window can receive Escape.
        val keyboard = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val escape = KeyEventDispatcher { event ->
            if (event.id != AwtKeyEvent.KEY_PRESSED || event.keyCode != AwtKeyEvent.VK_ESCAPE) {
                return@KeyEventDispatcher false
            }
            dismiss()
            true
        }
        // The photo canvas is an AWT sibling outside the Compose input tree.
        val toolkit = Toolkit.getDefaultToolkit()
        val photoPress = AWTEventListener { event ->
            if (event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED &&
                (event.component === photoViewport || photoViewport.isAncestorOf(event.component))) {
                dismiss()
            }
        }
        keyboard.addKeyEventDispatcher(escape)
        toolkit.addAWTEventListener(photoPress, AWTEvent.MOUSE_EVENT_MASK)
        onDispose {
            owner?.removeWindowListener(minimize)
            owner?.removeComponentListener(hide)
            keyboard.removeKeyEventDispatcher(escape)
            toolkit.removeAWTEventListener(photoPress)
        }
    }
    val gap = with(LocalDensity.current) { 3.dp.roundToPx() }
    val position = remember(gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val left = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left
                    else anchorBounds.right - popupContentSize.width
                val rightLimit = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
                val bottomLimit = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
                val below = anchorBounds.bottom + gap
                val above = anchorBounds.top - popupContentSize.height - gap
                val top = when {
                    below <= bottomLimit -> below
                    above >= 0 -> above
                    else -> below.coerceIn(0, bottomLimit)
                }
                return IntOffset(left.coerceIn(0, rightLimit), top)
            }
        }
    }
    val menu: @Composable () -> Unit = {
        val colors = MaterialTheme.colorScheme
        val shape = if (Platform.isWindows()) RectangleShape else RoundedCornerShape(6.dp)
        val focus = LocalFocusManager.current
        val requester = remember { FocusRequester() }
        Column(
            modifier.widthIn(min = 80.dp).width(IntrinsicSize.Max).heightIn(max = 320.dp)
                .clip(shape).background(colors.surfaceVariant).border(1.dp, colors.outlineVariant, shape)
                .onPreviewKeyEvent {
                    if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (it.key) {
                        Key.DirectionDown -> focus.moveFocus(FocusDirection.Next)
                        Key.DirectionUp -> focus.moveFocus(FocusDirection.Previous)
                        else -> false
                    }
                }
                .focusRequester(requester).focusable()
                .verticalScroll(rememberScrollState()).padding(4.dp),
            content = content,
        )
        LaunchedEffect(Unit) { requester.requestFocus() }
    }
    if (Platform.isWindows()) {
        WindowsEditorPopup(photoViewport, position, dismiss, content = menu)
    } else {
        Popup(
            popupPositionProvider = position,
            onDismissRequest = onDismiss,
            properties = PopupProperties(focusable = true),
            content = menu,
        )
    }
}

@Composable
internal fun EditorDropdownItem(
    label: String, selected: Boolean, enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null, onHighlight: ((Boolean) -> Unit)? = null,
    showFullLabel: Boolean = false, shortcut: EditorShortcut? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    if (onHighlight != null) {
        val update by rememberUpdatedState(onHighlight)
        LaunchedEffect(hovered, focused, enabled) { update(enabled && (hovered || focused)) }
    }
    val background = when {
        enabled && (hovered || focused) -> colors.primary.copy(alpha = 0.18f)
        selected -> colors.primary.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
    Box(
        Modifier.fillMaxWidth().height(30.dp).clip(RoundedCornerShape(4.dp))
            .background(background)
            .hoverable(interactions, enabled = enabled)
            .clickable(interactionSource = interactions, indication = null, enabled = enabled, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            leading?.invoke()
            val text: @Composable () -> Unit = {
                Text(label, color = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.weight(1f)) {
                if (showFullLabel) FullLabelTooltip(label, text) else text()
            }
            if (shortcut != null) {
                Text(shortcut.hint, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
            if (selected) {
                Text("✓", color = colors.primary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun FullLabelTooltip(label: String, content: @Composable () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    var anchor by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var show by remember { mutableStateOf(false) }
    val allowed = hovered && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(allowed, label) {
        show = false
        if (allowed) {
            delay(450)
            show = true
        }
    }
    Box(Modifier.hoverable(interactions).onGloballyPositioned { anchor = it }) { content() }
    if (show && allowed) NativeHoverTooltip(label, anchor)
}

@Composable
private fun FilmstripDock(state: EditorState, workspace: WorkspaceUi, viewport: Container, maxHeight: Dp) {
    val minHeight = filmstripHeightRange.start.dp
    val height = workspace.layout.filmstripHeight.dp.coerceIn(minHeight, maxHeight)
    Column(Modifier.fillMaxWidth()) {
        DockHandle(DockPanel.Filmstrip, workspace, Modifier.fillMaxWidth().height(dockHandleSize),
            height, minHeight..maxHeight) { newHeight ->
            workspace.update { copy(filmstripHeight = newHeight.value) }
        }
        if (DockPanel.Filmstrip !in workspace.layout.hiddenDocks) Filmstrip(state, viewport, height, workspace.layout.showFilmstripNames, workspace.layout.advanceAfterRating)
    }
}

@Composable
private fun Filmstrip(
    state: EditorState, viewport: Container, height: Dp, showNames: Boolean, advanceAfterRating: Boolean,
) {
    val stripState = rememberLazyListState()
    val revealed = state.brushPhoto ?: state.selected
    val selection = revealed?.let { "${state.selectedIndex}:${it.id}" }
    var revealedSelection by rememberSaveable { mutableStateOf<String?>(null) }
    val photoHeight = height - 39.dp
    val colors = MaterialTheme.colorScheme
    val scrollbar = LocalScrollbarStyle.current.copy(
        thickness = 7.dp,
        shape = RoundedCornerShape(4.dp),
        unhoverColor = colors.outline.copy(alpha = 0.55f),
        hoverColor = colors.outline,
    )
    Island(
        Modifier.fillMaxWidth().height(height).pointerInput(stripState) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type != PointerEventType.Scroll) continue
                    val change = event.changes.firstOrNull() ?: continue
                    val delta = change.scrollDelta
                    // Let LazyRow handle a horizontal gesture directly.
                    if (!change.isConsumed && abs(delta.y) > abs(delta.x)) {
                        stripState.dispatchRawDelta(delta.y * 72.dp.toPx())
                        change.consume()
                    }
                }
            }
        },
        padding = 4.dp, spacing = 3.dp,
    ) {
        suspend fun revealSelected() {
            val index = if (state.brushPhoto != null) state.photos.indexOfFirst { it.id == revealed?.id }
                else state.selectedIndex
            if (index >= 0) {
                val layout = stripState.layoutInfo
                val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
                if (item == null) {
                    stripState.scrollToItem(index)
                } else if (item.offset < layout.viewportStartOffset) {
                    stripState.scrollBy((item.offset - layout.viewportStartOffset).toFloat())
                } else if (item.size <= layout.viewportSize.width && item.offset + item.size > layout.viewportEndOffset) {
                    stripState.scrollBy((item.offset + item.size - layout.viewportEndOffset).toFloat())
                }
            }
        }
        LaunchedEffect(selection) {
            if (selection != revealedSelection) {
                revealSelected()
                revealedSelection = selection
            }
            val photoId = revealed?.id
            var lastWidth: Int? = null
            snapshotFlow { stripState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == photoId }?.size }
                .collect { width ->
                    if (width != null && lastWidth != null && width != lastWidth && !stripState.isScrollInProgress) {
                        revealSelected()
                    }
                    lastWidth = width
                }
        }
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            FilmstripStep(state, -1)
            LazyRow(
                Modifier.weight(1f).fillMaxHeight(), state = stripState,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                itemsIndexed(state.photos, key = { _, photo -> photo.id }) { index, photo ->
                    PhotoContextArea(photo, { state.select(index) }) {
                        FilmstripPhoto(state, photo, index == state.selectedIndex, photoHeight, showNames) {
                            if (state.copyingPhoto) state.selectBrushPhoto(photo) else state.select(index)
                        }
                    }
                }
            }
            FilmstripStep(state, 1)
        }
        Row(Modifier.fillMaxWidth().height(28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            state.selected?.let { FilmstripRating(state, it, advanceAfterRating) }
            FilmstripFilters(state, viewport)
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Box(Modifier.fillMaxWidth().height(scrollbar.thickness).clip(scrollbar.shape).background(colors.background))
                HorizontalScrollbar(
                    adapter = rememberScrollbarAdapter(stripState),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Filmstrip scroll bar" },
                    style = scrollbar,
                )
            }
        }
    }
}

@Composable
private fun FilmstripStep(state: EditorState, direction: Int) {
    val enabled = !state.cropping && state.canStep(direction)
    val label = if (state.copyingPhoto) {
        if (direction < 0) "Previous source" else "Next source"
    } else if (direction < 0) "Previous photo" else "Next photo"
    Box(
        Modifier.width(24.dp).fillMaxHeight().clickable(enabled = enabled, role = Role.Button) { state.step(direction) }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        val tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 0.85f else 0.28f)
        Canvas(Modifier.size(13.dp)) {
            val head = if (direction < 0) 0.30f else 0.70f
            val tail = 1f - head
            val center = Offset(size.width * head, size.height * 0.50f)
            val stroke = 1.4.dp.toPx()
            drawLine(tint, Offset(size.width * tail, size.height * 0.19f), center, stroke)
            drawLine(tint, center, Offset(size.width * tail, size.height * 0.81f), stroke)
        }
    }
}

@Composable
private fun FilmstripPhoto(
    state: EditorState, photo: Photo, selected: Boolean, height: Dp, showName: Boolean, onSelect: () -> Unit,
) {
    val thumbnailEdit = if (photo.editable) state.thumbnailEditOf(photo) else null
    val (fallback, edited) = photoThumbnails(state, photo, thumbnailEdit)
    val active = (edited ?: fallback).takeIf { photo.available }
    val edit = thumbnailEdit?.edit
    val originalRatio = fallback?.let { it.width.toFloat() / it.height }
        ?: state.pixels?.takeIf { selected }?.let { it.sourceWidth.toFloat() / it.sourceHeight }
        ?: 1.5f
    val ratio = edited?.let { it.width.toFloat() / it.height } ?: if (edit == null) originalRatio else {
        val cropped = originalRatio * edit.crop.width / edit.crop.height
        if (edit.turnsSideways) 1f / cropped else cropped
    }
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val source = state.brushPhoto?.id == photo.id
    val outline = if (selected || focused || source) colors.primary else colors.outlineVariant
    val rating = state.ratingOf(photo)
    val flag = state.flagOf(photo)
    Box(
        Modifier.width(height * ratio.coerceIn(0.08f, 12f)).fillMaxHeight().clip(RoundedCornerShape(4.dp))
            .background(matte).border(1.dp, outline, RoundedCornerShape(4.dp)).hoverable(interactions)
            .selectable(selected, interactionSource = interactions, indication = null, onClick = onSelect)
            .semantics { contentDescription = photo.name },
        contentAlignment = Alignment.Center,
    ) {
        if (active != null) {
            Image(active, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            Detail(photo.format.label)
        }
        val label = state.organizationOf(photo).color
        val hasEdits = LocalShowEditedBadges.current && photo.editable && state.hasPhotoEdits(photo)
        if (source || (selected && state.copyingPhoto)) {
            Text(if (source) "Source" else "Target", Modifier.align(Alignment.TopStart)
                .background(colors.primary).padding(horizontal = 4.dp),
                style = MaterialTheme.typography.labelSmall, color = colors.onPrimary)
        } else if (rating > 0 || flag != PhotoFlag.None || label != PhotoColorLabel.None) {
            Row(Modifier.align(Alignment.TopEnd).background(matte.copy(alpha = 0.8f)).padding(horizontal = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                ColorLabelDot(label)
                FlagBadge(flag)
                if (rating > 0) Detail("$rating★", numeric = true)
            }
        }
        if (showName || hovered || focused) {
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(matte.copy(alpha = 0.8f)).padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(photo.name, Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                if (hasEdits) EditedPhotoBadge()
            }
        } else if (hasEdits) {
            Box(Modifier.align(Alignment.BottomStart).background(matte.copy(alpha = 0.8f)).padding(horizontal = 2.dp)) {
                EditedPhotoBadge()
            }
        }
    }
}

@Composable
private fun photoThumbnails(
    state: EditorState, photo: Photo, edit: ThumbnailEdits?,
): Pair<ImageBitmap?, ImageBitmap?> {
    val fallback by produceState<ImageBitmap?>(null, photo.path, photo.raster, photo.available) {
        value = withContext(thumbnailDispatcher) {
            if (!photo.available) return@withContext null
            try {
                loadThumbnail(photo).toComposeImageBitmap()
            } catch (_: Exception) {
                null
            }
        }
    }
    var edited by remember(photo.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(photo.id, edit) {
        edited = if (edit == null) null else {
            delay(130)
            state.loadEditedThumbnail(photo, edit)
        }
    }
    return fallback to edited.takeIf { edit != null }
}

@Composable
internal fun Thumbnail(
    state: EditorState,
    photo: Photo,
    selected: Boolean,
    modifier: Modifier,
    onOpen: (() -> Unit)? = null,
    onSelect: () -> Unit,
) {
    val edit = if (photo.editable) state.thumbnailEditOf(photo) else null
    val (fallback, edited) = photoThumbnails(state, photo, edit)
    val bitmap = (edited ?: fallback).takeIf { photo.available }
    val rating = state.ratingOf(photo)
    val flag = state.flagOf(photo)
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    PhotoContextArea(photo, onOpen ?: onSelect) {
        Column(
            modifier.clip(shape)
                .background(when {
                    selected -> colors.primary.copy(alpha = 0.12f)
                    hovered -> colors.primary.copy(alpha = 0.06f)
                    else -> colors.surfaceVariant
                })
                .border(1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
                .hoverable(interactions)
                .then(if (onOpen == null) Modifier.selectable(selected, role = Role.Tab, onClick = onSelect)
                    else Modifier.combinedClickable(role = Role.Tab, onClick = onSelect, onDoubleClick = onOpen)
                        .semantics { this.selected = selected })
                .padding(2.dp),
        ) {
            Box(
                Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(3.dp)).background(matte),
                contentAlignment = Alignment.Center,
            ) {
                val image = bitmap
                if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                else Detail(if (photo.available) photo.format.label else photo.previewLabel)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ColorLabelDot(state.organizationOf(photo).color)
                Text(
                    photo.path.name, Modifier.weight(1f),
                    color = colors.onSurface, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                if (photo.id.copy > 0) Detail("VC ${photo.id.copy}", numeric = true)
                if (LocalShowEditedBadges.current && photo.editable && state.hasPhotoEdits(photo)) EditedPhotoBadge()
                FlagBadge(flag)
                if (rating > 0) Detail("$rating★", numeric = true)
            }
        }
    }
}

@Composable
private fun EditedPhotoBadge() {
    EditorGlyph(EditorIcon.Edits, MaterialTheme.colorScheme.onSurface,
        Modifier.size(14.dp).semantics { contentDescription = "Edited photo" })
}

@Composable
internal fun FlagBadge(flag: PhotoFlag) {
    if (flag == PhotoFlag.None) return
    val colors = MaterialTheme.colorScheme
    Text(
        flag.badge, Modifier.semantics { contentDescription = flag.label },
        color = if (flag == PhotoFlag.Reject) colors.error else colors.primary,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
internal fun PanelTitle(
    text: String,
    modifier: Modifier = Modifier,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    Text(
        text, modifier, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = overflow,
    )
}

@Composable
internal fun Detail(text: String, error: Boolean = false, numeric: Boolean = false) {
    Text(
        text,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = if (numeric) FontFamily.Monospace else null,
    )
}

@Composable
internal fun Action(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    primary: Boolean = false,
    selected: Boolean = false,
    description: String? = null,
    horizontalPadding: Dp = 7.dp,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    val emphasized = primary && enabled
    val background = when {
        emphasized -> colors.primary
        selected && enabled -> colors.primary.copy(alpha = 0.14f)
        else -> colors.surfaceVariant
    }
    Box(
        modifier.height(25.dp).clip(shape)
            .background(background)
            .border(1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { description?.let { contentDescription = it } }
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        val tint = if (emphasized) colors.onPrimary else colors.onSurface
        Text(label, color = tint.copy(alpha = if (enabled) 1f else 0.4f), style = MaterialTheme.typography.labelMedium)
    }
}

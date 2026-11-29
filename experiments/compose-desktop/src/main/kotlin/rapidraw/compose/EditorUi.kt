package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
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
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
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
import androidx.compose.ui.window.DialogProperties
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
import java.nio.file.FileAlreadyExistsException
import java.time.LocalDateTime
import java.util.Locale
import javax.swing.SwingUtilities
import kotlin.io.path.name
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val matte = Color(photoMatteChannel, photoMatteChannel, photoMatteChannel)
private val exportScrim = Color.Black.copy(alpha = 0.60f)
private val dockHandleSize = 14.dp
private val minimumLibraryWidth = 132.dp
private val minimumAdjustmentWidth = 146.dp
private val minimumPreviewWidth = 300.dp
private val ratingKeys = listOf(Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five)

@Composable
internal fun EditorScreen(
    state: EditorState,
    viewport: NativeViewport,
    workspace: WorkspaceUi,
    chooseFolder: () -> Unit,
    chooseLut: () -> Unit,
    chooseExportFolder: (ExportOptions) -> Unit,
    relinkCatalog: (CatalogRoot) -> Unit,
    backupCatalog: () -> Unit,
    restoreCatalog: () -> Unit,
    chooseModel: () -> Unit,
    toggleFullscreen: () -> Unit,
) {
    IslandsTheme {
        val colors = MaterialTheme.colorScheme
        var showExport by remember { mutableStateOf(false) }
        val exportOpen = showExport && state.canExport
        val screenState = rememberSaveableStateHolder()
        val keyboardFocus = remember { FocusRequester() }
        val sliderValueFocus = remember { mutableStateOf<FocusRequester?>(null) }
        LaunchedEffect(state.photoFocusRequest) { keyboardFocus.requestFocus() }
        Column(
            modifier = Modifier.fillMaxSize().background(if (state.photoFullscreen) matte else colors.background)
                .drawWithContent {
                    drawContent()
                    // The separately owned Windows dialog does not draw Material's scrim.
                    if (exportOpen && Platform.isWindows()) drawRect(exportScrim)
                }
                .padding(if (state.photoFullscreen) 0.dp else 6.dp)
                .onPreviewKeyEvent {
                    if (sliderValueFocus.value != null || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val key = it.key
                    when {
                        state.photoFullscreen && key == Key.Escape -> toggleFullscreen()
                        state.settingsVisible && key == Key.Escape -> state.showSettings(false)
                        state.settingsVisible -> return@onPreviewKeyEvent false
                        !showExport && state.cullPhotos != null && key == Key.Escape -> state.endCulling()
                        state.cropping && key == Key.Escape -> state.cancelCrop()
                        state.healingBrush && key == Key.Escape -> state.finishHealing()
                        (state.maskTool != null || state.selectedMask != null) && key == Key.Escape -> state.finishMasks()
                        state.pickingWhiteBalance && key == Key.Escape -> state.toggleWhiteBalancePicker()
                        state.cropping && key == Key.Enter -> state.applyCrop()
                        !showExport && state.comparison != Comparison.Off && key == Key.Escape -> state.selectComparison(Comparison.Off)
                        !showExport && !state.libraryVisible && !state.pattern && key == Key.Escape && state.folder != null ->
                            state.showLibrary(true)
                        !showExport && key == Key.PageUp && state.canStep(-1) &&
                            (!state.libraryVisible || state.catalogue.scope == null && !state.semantic.visible) -> state.step(-1)
                        !showExport && key == Key.PageDown && state.canStep(1) &&
                            (!state.libraryVisible || state.catalogue.scope == null && !state.semantic.visible) -> state.step(1)
                        !showExport && !state.libraryVisible && state.cullPhotos == null && !state.cropping &&
                            it.isAltPressed && !it.isCtrlPressed && !it.isMetaPressed && !it.isShiftPressed &&
                            key in listOf(Key.DirectionLeft, Key.DirectionRight) -> {
                            val direction = if (key == Key.DirectionLeft) -1 else 1
                            if (state.canStep(direction)) state.step(direction)
                        }
                        !showExport && !state.libraryVisible && state.cullPhotos == null && !state.cropping &&
                            state.session != null && !it.isAltPressed && !it.isCtrlPressed &&
                            !it.isMetaPressed && !it.isShiftPressed && key in ratingKeys -> state.rate(ratingKeys.indexOf(key))
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                }
                .onKeyEvent {
                    if (showExport || state.settingsVisible || it.type != KeyEventType.KeyDown || it.isAltPressed ||
                        it.isMetaPressed || it.isShiftPressed) return@onKeyEvent false
                    if (state.libraryVisible && it.key == Key.A && it.isCtrlPressed) {
                        if (state.semantic.visible) return@onKeyEvent false
                        if (state.catalogue.scope == null) state.selectAllInGrid()
                        else state.catalogue.selectAllLoaded()
                        return@onKeyEvent true
                    }
                    if (it.isCtrlPressed) return@onKeyEvent false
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
                    if (state.libraryVisible && (state.catalogue.scope != null || state.semantic.visible)) {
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
            val area = Modifier.weight(1f).fillMaxWidth()
            val showSettings = { state.showSettings(true) }
            if (state.photoFullscreen) {
                Box(area.onGloballyPositioned { viewport.place(it.boundsInRoot()) })
            } else if (state.settingsVisible) {
                SettingsScreen(state, workspace, viewport.component, area, chooseModel) { state.showSettings(false) }
            } else if (culling != null) {
                CullPanel(state, viewport, culling, Modifier.weight(1f).fillMaxWidth()) { showExport = true }
            } else if (state.libraryVisible) {
                screenState.SaveableStateProvider("gallery") {
                    PhotoGrid(state, workspace, viewport.component, area, chooseFolder,
                        relinkCatalog, backupCatalog, restoreCatalog, showSettings) { showExport = true }
                }
            } else {
                screenState.SaveableStateProvider("editor") {
                    CompositionLocalProvider(LocalSliderValueFocus provides sliderValueFocus) {
                        EditorPanels(state, viewport, workspace, area, chooseFolder, chooseLut, { showExport = true },
                            toggleFullscreen, showSettings)
                    }
                }
            }
            if (!state.photoFullscreen) {
                state.exportProgress?.let { progress -> ExportStatus(progress, state.exportCancelling, state::cancelExport) }
                state.notice?.let { Detail(it) }
            }
        }
        if (exportOpen) {
            DisposableEffect(viewport) {
                viewport.setModalDim(exportScrim.alpha)
                onDispose { viewport.setModalDim(0f) }
            }
            ExportDialog(
                state.exportOptions, state.exportCount, state.exportExampleSource, viewport.component,
                close = { showExport = false },
            ) { options ->
                showExport = false
                chooseExportFolder(options)
            }
        }
    }
}

@Composable
private fun EditorCommandBar(
    state: EditorState, viewport: Container, showExport: () -> Unit, toggleFullscreen: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 2.dp)) {
        val flank = if (maxWidth >= 480.dp) Modifier.width(174.dp) else Modifier
        val compactZoom = maxWidth < 360.dp
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(flank, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!state.pattern) {
                    EditorIconButton(EditorIcon.Gallery, "Back to gallery", { state.showLibrary(true) }, enabled = !state.cropping)
                    ComparisonMenu(state, viewport)
                    ZoomMenu(state.viewTransform.zoom, viewport, state::setZoom,
                        iconButton = true, enabled = state.canZoom, showValue = !compactZoom)
                }
                EditorIconButton(EditorIcon.Grid, if (state.guides) "Hide grid" else "Show grid",
                    state::toggleGuides, enabled = !state.cropping && (state.canZoom || state.canAdjust), selected = state.guides)
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                PanelTitle(state.selected?.name ?: if (state.pattern) "GPU test pattern" else "Preview",
                    overflow = TextOverflow.MiddleEllipsis)
                state.pixels?.let { pixels ->
                    val status = when {
                        state.cameraLoading -> "Loading camera JPEG…"
                        state.comparison != Comparison.Off -> state.comparison.label
                        else -> null
                    }
                    val size = "${pixels.sourceWidth} × ${pixels.sourceHeight}"
                    Text(listOfNotNull(size, status).joinToString(" · "),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(flank, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
                EditorIconButton(EditorIcon.Fullscreen, "View photo fullscreen (F). Press Esc to exit",
                    toggleFullscreen, enabled = state.canShowPhotoFullscreen)
                if (!state.pattern) {
                    EditorIconButton(EditorIcon.Save, "Save edits", state::save, enabled = state.canSave)
                    EditorIconButton(EditorIcon.Export, "Export photo", showExport, enabled = state.canExport, primary = true)
                }
            }
        }
    }
}

@Composable
private fun EditorPanels(
    state: EditorState, viewport: NativeViewport, workspace: WorkspaceUi, modifier: Modifier,
    chooseFolder: () -> Unit, chooseLut: () -> Unit, showExport: () -> Unit, toggleFullscreen: () -> Unit,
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
        val defaultLibrary = (maxWidth * 0.15f).coerceIn(190.dp, 260.dp)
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
            if (libraryOpen) LibraryPanel(state, workspace, viewport.component,
                Modifier.width(libraryWidth).fillMaxHeight(), chooseFolder, showSettings)
            val libraryLimit = (availablePanelsWidth - adjustmentWidth).coerceAtLeast(minimumLibraryWidth)
            DockHandle(DockPanel.Library, workspace, handle, libraryWidth, minimumLibraryWidth..libraryLimit, startResize) { width ->
                workspace.update { copy(libraryWidth = width.value) }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                val maxFilmstripHeight = (maxHeight * 0.45f)
                    .coerceIn(filmstripHeightRange.start.dp, filmstripHeightRange.endInclusive.dp)
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    PreviewPanel(state, viewport, Modifier.weight(1f).fillMaxWidth(), showExport, toggleFullscreen)
                    if (state.photos.isNotEmpty()) FilmstripDock(state, workspace, viewport.component, maxFilmstripHeight)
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
private fun DockHandle(
    panel: DockPanel, workspace: WorkspaceUi, modifier: Modifier,
    size: Dp, sizeRange: ClosedRange<Dp>, startResize: () -> Unit = {}, resizeTo: (Dp) -> Unit,
) {
    val hidden = panel in workspace.layout.hiddenDocks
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
        if (panel !in workspace.layout.hiddenDocks) {
            requestedSize += with(density) { pixels.toDp() } * direction
            resizeTo(requestedSize.coerceIn(sizeRange))
        }
    }

    Box(
        modifier.background(colors.background)
            .semantics {
                contentDescription = "${panel.label} divider"
                stateDescription = if (hidden) "Collapsed" else "Expanded"
                onClick(if (hidden) "Show ${panel.label}" else "Hide ${panel.label}") {
                    workspace.toggleDock(panel)
                    true
                }
            }
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown || it.isAltPressed || it.isCtrlPressed ||
                    it.isMetaPressed || it.isShiftPressed) return@onKeyEvent false
                if (it.key == Key.Enter || it.key == Key.Spacebar) {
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
            .pointerInput(panel, workspace, hidden) {
                detectTapGestures(
                    onTap = {
                        focus.requestFocus()
                        if (hidden) workspace.toggleDock(panel)
                    },
                    onDoubleTap = if (hidden) null else { _ ->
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
private fun LibraryPanel(
    state: EditorState, workspace: WorkspaceUi, photoViewport: Container, modifier: Modifier, chooseFolder: () -> Unit,
    showSettings: () -> Unit,
) {
    Island(modifier, padding = 7.dp, spacing = 4.dp) {
        Action("Open folder…", chooseFolder)
        if (!state.pattern) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Action("Catalogue", { state.showCatalog(true) })
                Spacer(Modifier.weight(1f))
                EditorIconButton(EditorIcon.Settings, "Settings", showSettings, enabled = !state.cropping)
            }
        }
        FolderSources(workspace, state.folder, { state.openFolder(it) }, Modifier.fillMaxWidth(), compact = true)
        val folder = state.folder
        if (folder == null) {
            return@Island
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
                        Box(
                            Modifier.size(15.dp).clip(RoundedCornerShape(3.dp))
                                .border(1.dp, if (marked) colors.primary else colors.outlineVariant, RoundedCornerShape(3.dp))
                                .clickable(role = Role.Checkbox) { state.mark(photo) }
                                .semantics { contentDescription = if (marked) "Remove from export selection" else "Mark for export" },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (marked) Text("✓", color = colors.primary, style = MaterialTheme.typography.bodySmall)
                        }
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
    Island(modifier, padding = 5.dp, spacing = 2.dp) {
        val message = state.gpuError ?: state.message
        EditorCommandBar(state, viewport.component, showExport, toggleFullscreen)
        message?.let { Detail(it, error = state.gpuError != null) }
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 3.dp).background(matte)
                .onGloballyPositioned { viewport.place(it.boundsInRoot()) },
        )
    }
}

@Composable
private fun FilmstripRating(state: EditorState, photo: Photo) {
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
                    { state.rate(if (rating == number) 0 else number) },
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
private fun CropAspectMenu(aspect: CropAspect, photoViewport: Container, select: (CropAspect) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    Box {
        Action("${aspect.label} ▾", { expanded = true }, description = "Crop aspect, ${aspect.label}")
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier.width(110.dp)) {
            for ((name, ratio) in CropAspect.presets) {
                EditorDropdownItem(name, selected = name == aspect.label) {
                    select(ratio)
                    expanded = false
                }
            }
            EditorDropdownItem("Custom…", selected = CropAspect.presets.none { it.first == aspect.label }) {
                expanded = false
                custom = true
            }
        }
    }
    if (custom) CustomCropAspectDialog(aspect, { custom = false }) { ratio ->
        select(ratio)
        custom = false
    }
}

@Composable
private fun CustomCropAspectDialog(initial: CropAspect, close: () -> Unit, select: (CropAspect) -> Unit) {
    val parts = initial.label.split(':')
    var width by remember { mutableStateOf(parts.first().takeIf { initial.code > 0f }.orEmpty()) }
    var height by remember { mutableStateOf(parts.getOrElse(1) { "1" }) }
    val ratio = CropAspect.custom(width, height)
    AlertDialog(
        onDismissRequest = close,
        title = { PanelTitle("Custom crop aspect") },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(width, { width = it }, Modifier.weight(1f), label = { Text("Width") }, singleLine = true)
                OutlinedTextField(height, { height = it }, Modifier.weight(1f), label = { Text("Height") }, singleLine = true)
            }
        },
        confirmButton = { Action("Set ratio", { ratio?.let(select) }, enabled = ratio != null, primary = true) },
        dismissButton = { Action("Cancel", close) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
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
private fun ZoomMenu(
    zoom: Float, photoViewport: Container, setZoom: (Float) -> Unit, iconButton: Boolean = false,
    enabled: Boolean = true, showValue: Boolean = true,
) {
    val percent = String.format(Locale.ROOT, "%.1f", zoom * 100f).removeSuffix(".0")
    val label = if (zoom == 0f) "Fit" else "$percent%"
    var expanded by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    Box {
        if (iconButton) {
            EditorIconButton(EditorIcon.Zoom, "Zoom presets, current $label", { expanded = true },
                enabled = enabled, selected = expanded, value = label.takeIf { showValue })
        } else {
            Action("$label ▾", { expanded = true }, enabled = enabled, selected = expanded, description = "Zoom presets, current $label")
        }
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier.width(98.dp)) {
            for ((name, scale) in listOf("Fit" to 0f, "25%" to 0.25f, "50%" to 0.5f, "100%" to 1f)) {
                EditorDropdownItem(name, selected = zoom == scale) {
                    setZoom(scale)
                    expanded = false
                }
            }
            EditorDropdownItem("Custom…", selected = false) {
                expanded = false
                custom = true
            }
        }
    }
    if (custom) {
        var input by remember { mutableStateOf(percent.takeIf { zoom > 0f }.orEmpty()) }
        val value = input.trim().removeSuffix("%").trim().replace(',', '.').toFloatOrNull()
            ?.takeIf { it in 5f..200f }
        val focus = remember { FocusRequester() }
        val accept = {
            value?.let {
                setZoom(it / 100f)
                custom = false
            }
            Unit
        }
        AlertDialog(
            onDismissRequest = { custom = false },
            title = { PanelTitle("Custom zoom") },
            text = {
                OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().focusRequester(focus)
                    .onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown && it.key == Key.Enter && value != null) {
                            accept()
                            true
                        } else false
                    },
                    label = { Text("Zoom (%)") }, supportingText = { Text("5–200%") }, singleLine = true)
                LaunchedEffect(Unit) { focus.requestFocus() }
            },
            confirmButton = { Action("Set zoom", accept, enabled = value != null, primary = true) },
            dismissButton = { Action("Cancel", { custom = false }) },
            containerColor = MaterialTheme.colorScheme.surface,
        )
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
            Action("←", { state.endCulling() }, description = "Back to gallery")
            PanelTitle("Compare ${photos.size} photos", Modifier.weight(1f))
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
                EditorIconButton(EditorIcon.Crop, "Crop", state::beginCrop, enabled = state.canAdjust)
                if (state.canHeal) EditorIconButton(EditorIcon.Heal, "Healing brush", state::beginHealing)
                if (state.canMask) {
                    EditorIconButton(EditorIcon.Mask, "Local masks", workspace::showMasks,
                        selected = workspace.layout.adjustmentPage == AdjustmentPage.Masks || state.maskTool != null)
                }
                EditMenu(state, viewport, presetsOnly = true)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            EditorIconButton(EditorIcon.Undo, "Undo (Ctrl+Z)", state::undo, enabled = session.canUndo)
            EditorIconButton(EditorIcon.Redo, "Redo (Ctrl+Y)", state::redo, enabled = session.canRedo)
            EditHistory(state, session, viewport)
        }
    }
}

@Composable
private fun CropControls(state: EditorState, crop: CropDraft, viewport: Container) {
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
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            CropAspectMenu(crop.aspect.oriented(crop.turns), viewport, state::changeCropAspect)
            EditorIconButton(EditorIcon.RotateLeft, "Rotate 90° counterclockwise", { state.rotate(-1) })
            EditorIconButton(EditorIcon.RotateRight, "Rotate 90° clockwise", { state.rotate(1) })
        }
        EditSlider("Straighten", crop.angle, -maximumStraightenAngle..maximumStraightenAngle,
            SliderFormat.Angle, {}, onChanged = state::straighten)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Action("Horizon", state::toggleHorizon, selected = state.drawingHorizon,
                description = if (state.drawingHorizon) "Draw along the horizon or a vertical edge" else "Straighten with a line")
            Action(if (state.straightening) "Analyzing…" else "Auto straighten", state::autoStraighten,
                enabled = !state.straightening && state.pixels != null)
            Action("Guided", state::beginPerspective, enabled = state.pixels != null,
                selected = crop.perspective.isNotEmpty(), description = "Guided perspective correction")
        }
    }
}

@Composable
private fun AdjustmentPanel(
    state: EditorState, viewport: NativeViewport, workspace: WorkspaceUi, modifier: Modifier,
    chooseLut: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Island(modifier, padding = 8.dp, spacing = 6.dp) {
        val crop = state.cropDraft
        val activeTool = crop != null || state.healingBrush
        PanelTitle(when {
            state.drawingPerspective -> "Guided perspective"
            crop != null -> "Crop"
            state.healingBrush -> "Healing brush"
            else -> "Adjustments"
        })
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
            state.session?.let { AdjustmentTools(state, it, workspace, viewport.component) }
        }
        if (!activeTool && (state.folder != null || state.pattern)) {
            val histogram = viewport.histogram
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                EditorIconButton(EditorIcon.Clipping, "Show clipped shadows in blue and highlights in red",
                    state::toggleClipping, enabled = state.pixels != null, selected = state.clipping)
                Spacer(Modifier.weight(1f))
                if (histogram != null) {
                    val shadows = String.format(Locale.ROOT, "%.0f%%", histogram.clippedShadows)
                    val highlights = String.format(Locale.ROOT, "%.0f%%", histogram.clippedHighlights)
                    Box(Modifier.semantics { contentDescription = "Shadows clipped $shadows, highlights clipped $highlights" }) {
                        Detail("$shadows / $highlights", numeric = true)
                    }
                }
            }
            HistogramPlot(histogram)
        }

        val requestedPage = workspace.layout.adjustmentPage
        val page = if (state.pattern || !state.canAdjust || requestedPage == AdjustmentPage.Masks && !state.canMask) {
            AdjustmentPage.Light
        } else requestedPage
        val bm3dPanelVisible = !activeTool && page == AdjustmentPage.Detail && ToolSection.Bm3d in workspace.layout.expanded
        if (state.bm3dRunning && !bm3dPanelVisible) {
            Bm3dStatus(state)
        }
        if (!activeTool && !state.pattern && state.canAdjust) {
            val pages = AdjustmentPage.entries.takeWhile { it != AdjustmentPage.Masks }
            PrimaryTabRow(
                selectedTabIndex = pages.indexOf(page).coerceAtLeast(0),
                containerColor = colors.surface,
                indicator = {
                    val index = pages.indexOf(page)
                    if (index >= 0) androidx.compose.material3.TabRowDefaults.PrimaryIndicator(
                        modifier = Modifier.tabIndicatorOffset(index, matchContentSize = true),
                        color = colors.primary,
                    )
                },
            ) {
                for (item in pages) {
                    Tab(
                        selected = page == item, onClick = { workspace.update { copy(adjustmentPage = item) } },
                        modifier = Modifier.semantics { contentDescription = "${item.label} adjustments" },
                    ) {
                        FullLabelTooltip(item.label) {
                            Text(item.label, Modifier.padding(vertical = 8.dp),
                                style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }
            }
        }
        val adjustmentScroll = key(page) { rememberScrollState() }
        val scroll = if (activeTool) key(crop != null, state.drawingPerspective) { rememberScrollState() } else adjustmentScroll
        LaunchedEffect(workspace.masksRequest) {
            if (workspace.masksRequest != 0) adjustmentScroll.scrollTo(0)
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            key(state.selected?.id) {
                Column(
                    Modifier.fillMaxSize().padding(end = 7.dp).verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (crop != null) {
                        CropControls(state, crop, viewport.component)
                        return@Column
                    }
                    if (state.healingBrush) {
                        val size = state.brushRadius * 200f
                        EditSlider("Size", size, 0.6f..8f, SliderFormat.FinePercent, {},
                            defaultValue = defaultHealingBrushRadius * 200f) {
                            state.resizeHealingBrush(it / 200f)
                        }
                        Action("Clear strokes", state::clearHealing, enabled = state.hasHealingStrokes && !state.findingHealingSource)
                        if (state.findingHealingSource) Detail("Finding source…")
                        return@Column
                    }
                    val edit = state.edit
                    val developed = state.pixels as? DevelopedRaw
                    if (state.canAdjust) {
                        when (page) {
                            AdjustmentPage.Light ->
                                ToolPanel(ToolSection.Basic, workspace) { BasicAdjustments(state, viewport.component, developed) }
                            AdjustmentPage.Color -> {
                                ColorAdjustments(state, canPickOnRaw = developed != null)
                                ColorTools(state, workspace, viewport.component)
                                ToolPanel(ToolSection.Lut, workspace) { LutPanel(state, viewport.component, chooseLut) }
                            }
                            AdjustmentPage.Detail -> {
                                ToolPanel(ToolSection.Bm3d, workspace) { Bm3dPanel(state) }
                                SignedSlider("Clarity", edit.clarity, state::finishEdit) {
                                    state.changeEdit(state.edit.copy(clarity = it))
                                }
                                SignedSlider("Structure", edit.structure, state::finishEdit) {
                                    state.changeEdit(state.edit.copy(structure = it))
                                }
                                SignedSlider("Dehaze", edit.dehaze, state::finishEdit) {
                                    state.changeEdit(state.edit.copy(dehaze = it))
                                }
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
                                if (developed != null) ToolPanel(ToolSection.Lens, workspace) { LensPanel(state, developed.lens) }
                                ToolPanel(ToolSection.ChromaticAberration, workspace) {
                                    SignedSlider("Red / Cyan", edit.chromaticAberrationRedCyan, state::finishEdit) {
                                        state.changeEdit(state.edit.copy(chromaticAberrationRedCyan = it))
                                    }
                                    SignedSlider("Blue / Yellow", edit.chromaticAberrationBlueYellow, state::finishEdit) {
                                        state.changeEdit(state.edit.copy(chromaticAberrationBlueYellow = it))
                                    }
                                }
                                ToolPanel(ToolSection.Defringe, workspace) {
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
                            AdjustmentPage.Masks -> ToolPanel(ToolSection.Masks, workspace) {
                                    key(state.selectedMask) { LocalMasksPanel(state) }
                                }
                        }
                    } else {
                        Detail(if (state.camera) "Camera JPEG reference" else "Select a photo to adjust the preview.")
                    }

                    val photo = state.selected
                    if (photo != null && page == AdjustmentPage.Light) {
                        ToolPanel(ToolSection.File, workspace) {
                            FileDetail("Format", photo.format.label)
                            if (DockPanel.Filmstrip in workspace.layout.hiddenDocks) {
                                FilmstripRating(state, photo)
                            } else {
                                val rating = state.ratingOf(photo)
                                FileDetail("Rating", if (rating == 0) "Unrated" else "$rating / 5")
                            }
                            state.previewLabel?.let { Detail(it) }
                            state.pixels?.let { FileDetail("Source size", "${it.sourceWidth} × ${it.sourceHeight}") }
                            state.metadataOf(photo)?.let { capture ->
                                if (capture.settings.isNotEmpty()) Detail(capture.settings)
                                capture.captured?.let { FileDetail("Captured", it.toString().replace('T', ' ')) }
                            }
                        }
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
private fun SignedSlider(
    label: String, value: Float, onFinish: () -> Unit, palette: List<Color> = emptyList(), onChange: (Float) -> Unit,
) {
    EditSlider(label, value, -100f..100f, SliderFormat.Signed, onFinish, palette = palette, onChanged = onChange)
}

@Composable
private fun BasicAdjustments(state: EditorState, photoViewport: Container, developed: DevelopedRaw?) {
    val edit = state.edit
    if (developed != null) RawProfileMenu(state, developed.hasCanonProfiles, photoViewport)
    EditSlider("Exposure", edit.exposure, -5f..5f, SliderFormat.Exposure,
        state::finishEdit, palette = SliderPalette.tone) { state.changeEdit(state.edit.copy(exposure = it)) }
    if (!state.pattern) {
        SignedSlider("Brightness", edit.brightness, state::finishEdit, palette = SliderPalette.tone) {
            state.changeEdit(state.edit.copy(brightness = it))
        }
        EditSlider("Contrast", edit.contrast, -100f..100f, SliderFormat.Signed, state::finishEdit) {
            state.changeEdit(state.edit.copy(contrast = it))
        }
        EditSlider("Highlights", edit.highlights, -100f..100f, SliderFormat.Signed, state::finishEdit, palette = SliderPalette.tone) {
            state.changeEdit(state.edit.copy(highlights = it))
        }
        EditSlider("Shadows", edit.shadows, -100f..100f, SliderFormat.Signed, state::finishEdit, palette = SliderPalette.tone) {
            state.changeEdit(state.edit.copy(shadows = it))
        }
        SignedSlider("Whites", edit.whites, state::finishEdit, palette = SliderPalette.tone) {
            state.changeEdit(state.edit.copy(whites = it))
        }
        EditSlider("Blacks", edit.blacks, -100f..100f, SliderFormat.Signed, state::finishEdit, palette = SliderPalette.tone) {
            state.changeEdit(state.edit.copy(blacks = it))
        }
    }
    Action("Reset edits", state::reset, enabled = !state.cropping && edit != Edit(rawProfile = edit.rawProfile))
}

@Composable
private fun ColorAdjustments(state: EditorState, canPickOnRaw: Boolean) {
    val edit = state.edit
    if (canPickOnRaw) {
        Action("White balance picker", state::toggleWhiteBalancePicker,
            enabled = state.canPickWhiteBalance, selected = state.pickingWhiteBalance)
        if (state.pickingWhiteBalance) Detail("Click a neutral area in the photo.")
    }
    EditSlider("Temperature", edit.temperature, -100f..100f, SliderFormat.Signed, state::finishEdit, palette = SliderPalette.temperature) {
        state.changeEdit(state.edit.copy(temperature = it))
    }
    EditSlider("Tint", edit.tint, -100f..100f, SliderFormat.Signed, state::finishEdit, palette = SliderPalette.tint) {
        state.changeEdit(state.edit.copy(tint = it))
    }
    SignedSlider("Vibrance", edit.vibrance, state::finishEdit) {
        state.changeEdit(state.edit.copy(vibrance = it))
    }
    EditSlider("Saturation", edit.saturation, -100f..100f, SliderFormat.Signed, state::finishEdit) {
        state.changeEdit(state.edit.copy(saturation = it))
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun ExportDialog(
    initial: ExportOptions,
    count: Int,
    exampleSource: PhotoId?,
    photoViewport: Container,
    close: () -> Unit,
    submit: (ExportOptions) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf(initial) }
    var size by remember { mutableStateOf(initial.longestEdge.takeIf { it > 0 }?.toString().orEmpty()) }
    var presets by remember { mutableStateOf(emptyList<String>()) }
    var presetName by remember { mutableStateOf<String?>(null) }
    var presetsOpen by remember { mutableStateOf(false) }
    var tokensOpen by remember { mutableStateOf(false) }
    var metadataOpen by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var presetMessage by remember { mutableStateOf<String?>(null) }
    var captureTime by remember { mutableStateOf<LocalDateTime?>(null) }
    val edge = size.toIntOrNull()
    val validSize = size.isEmpty() || (edge != null && edge > 0)
    val template = ExportNameTemplate.parse(options.filenameTemplate)
    val valid = validSize && template != null
    val current = options.copy(longestEdge = edge ?: 0)
    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { ExportPresets.names() } }
            .onSuccess { presets = it }
            .onFailure { presetMessage = "Could not read export presets." }
    }
    val needsCaptureTime = template?.needsCaptureTime == true
    LaunchedEffect(exampleSource, needsCaptureTime) {
        captureTime = if (exampleSource != null && needsCaptureTime) {
            runCatching { withContext(Dispatchers.IO) { exportCaptureTime(exampleSource.source) } }.getOrNull()
        } else null
    }

    val shape = RoundedCornerShape(10.dp)
    AlertDialog(
        onDismissRequest = close,
        modifier = Modifier.border(1.dp, Color.White.copy(alpha = 0.14f), shape),
        shape = shape,
        properties = DialogProperties(scrimColor = exportScrim, animateTransition = false),
        title = { PanelTitle(if (count == 1) "Export photo" else "Export $count photos") },
        text = {
            val refit = LocalAlertDialogRefit.current
            val showPresetName = presetName != null
            LaunchedEffect(refit, options.format, showPresetName, presetMessage, template != null) {
                refit?.invoke()
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        Action("Presets ▾", { presetsOpen = true }, enabled = presets.isNotEmpty() && !working)
                        EditorDropdown(presetsOpen, { presetsOpen = false }, photoViewport, Modifier.widthIn(min = 145.dp)) {
                            for (name in presets) {
                                EditorDropdownItem(name, selected = false) {
                                    presetsOpen = false
                                    working = true
                                    scope.launch {
                                        runCatching { withContext(Dispatchers.IO) { ExportPresets.load(name) } }
                                            .onSuccess { saved ->
                                                options = saved
                                                size = saved.longestEdge.takeIf { it > 0 }?.toString().orEmpty()
                                                presetMessage = null
                                            }.onFailure { presetMessage = it.message ?: "Could not load export preset." }
                                        working = false
                                    }
                                }
                            }
                        }
                    }
                    Action("Save preset…", { presetName = "" }, enabled = valid && !working && presetName == null)
                }
                presetName?.let { name ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(name, { presetName = it }, Modifier.weight(1f),
                            label = { Text("Preset name") }, singleLine = true, enabled = !working)
                        Action("Cancel", { presetName = null }, enabled = !working)
                        Action("Save", {
                            working = true
                            scope.launch {
                                runCatching {
                                    withContext(Dispatchers.IO) {
                                        ExportPresets.save(name, current)
                                        ExportPresets.names()
                                    }
                                }.onSuccess {
                                    presets = it
                                    presetName = null
                                    presetMessage = null
                                }.onFailure {
                                    presetMessage = if (it is FileAlreadyExistsException) "A preset with that name already exists."
                                        else it.message ?: "Could not save export preset."
                                }
                                working = false
                            }
                        }, enabled = valid && Presets.validName(name) && !working)
                    }
                }
                presetMessage?.let { Detail(it, error = true) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Action("JPEG", { options = options.copy(format = ExportFormat.Jpeg) }, selected = options.format == ExportFormat.Jpeg)
                    Action("16-bit TIFF", { options = options.copy(format = ExportFormat.Tiff) }, selected = options.format == ExportFormat.Tiff)
                }
                OutlinedTextField(
                    value = size,
                    onValueChange = { if (it.all(Char::isDigit)) size = it },
                    label = { Text("Longest edge (px)") },
                    placeholder = { Text("Original size") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    isError = !validSize,
                )
                if (options.format == ExportFormat.Jpeg) {
                    EditSlider("JPEG quality", options.jpegQuality.toFloat(), 1f..100f, SliderFormat.Number, {},
                        defaultValue = defaultJpegQuality.toFloat()) {
                        options = options.copy(jpegQuality = it.roundToInt())
                    }
                }
                Detail("Export noise reduction for photos without editor BM3D")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Action("Off", { options = options.copy(denoise = false) }, selected = !options.denoise)
                    Action("BM3D", { options = options.copy(denoise = true) }, selected = options.denoise)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        options.filenameTemplate, { options = options.copy(filenameTemplate = it) },
                        Modifier.weight(1f), label = { Text("Filename template") }, singleLine = true,
                        isError = template == null,
                    )
                    Box {
                        Action("Insert token ▾", { tokensOpen = true })
                        EditorDropdown(tokensOpen, { tokensOpen = false }, photoViewport, Modifier.width(175.dp)) {
                            for (token in ExportNameTemplate.tokenNames) {
                                EditorDropdownItem("{$token}", selected = false) {
                                    val suffix = "{$token}"
                                    val pattern = options.filenameTemplate
                                    options = options.copy(filenameTemplate = if (pattern.isEmpty()) suffix else "${pattern}_$suffix")
                                    tokensOpen = false
                                }
                            }
                        }
                    }
                }
                val example = template?.stem(exampleSource?.exportStem ?: "4T1A0277", 1, count, captureTime)
                if (example != null) Detail("${example}.${options.format.extension}")
                else Detail("Use a filename without path separators and choose tokens from the list.", error = true)
                Box {
                    Action("Metadata · ${options.metadata.label} ▾", { metadataOpen = true })
                    EditorDropdown(metadataOpen, { metadataOpen = false }, photoViewport, Modifier.width(154.dp)) {
                        for (policy in ExportMetadata.entries) {
                            EditorDropdownItem(policy.label, selected = options.metadata == policy) {
                                options = options.copy(metadata = policy)
                                metadataOpen = false
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Action("Choose folder…", { submit(current) }, enabled = valid && !working, primary = true)
        },
        dismissButton = { Action("Cancel", close) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

@Composable
private fun ExportStatus(progress: ExportProgress, cancelling: Boolean, cancel: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (cancelling) "Cancelling export…" else "Export ${progress.completed} / ${progress.total}  ${progress.current.orEmpty()}",
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        LinearProgressIndicator(progress = { progress.completed.toFloat() / progress.total }, modifier = Modifier.width(96.dp))
        Action("Cancel export", cancel, enabled = !cancelling)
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
    val active = mask and lens.available
    if (lens.available == 0) {
        Detail(when {
            range == null -> "No calibrated profile"
            focal == null -> "Focal length unavailable"
            focal !in range -> "Outside the measured range"
            else -> "No calibration for this exposure"
        })
        if (mask != 0) Action("Off", { state.setLensCorrections(0) })
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Action("Off", { state.setLensCorrections(0) }, selected = active == 0)
            Action("Auto", { state.setLensCorrections(lens.available) }, selected = active == lens.available)
        }
        for (correction in LensCorrection.entries) {
            if ((lens.available and correction.bit) == 0) continue
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                val checked = (active and correction.bit) != 0
                Action(if (checked) "✓" else "○", { state.setLensCorrections(active xor correction.bit) },
                    selected = checked, description = "${correction.label}, ${if (checked) "on" else "off"}")
                Detail(correction.label)
            }
        }
    }
}

private fun millimeters(value: Float): String = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

@Composable
private fun RawProfileMenu(state: EditorState, hasCanonProfiles: Boolean, photoViewport: Container) {
    val stored = state.edit.rawProfile
    val current = if (stored.canon && !hasCanonProfiles) RawProfile.Basic else stored
    var expanded by remember(state.selected?.id) { mutableStateOf(false) }
    Detail("RAW profile")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Action("${current.label} ▾", { expanded = true }, description = "RAW profile, ${current.label}")
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier.width(maxWidth)) {
            for (option in RawProfile.entries) {
                if (option.canon && !hasCanonProfiles) continue
                EditorDropdownItem(option.label, selected = option == current) {
                    state.setRawProfile(option)
                    expanded = false
                }
            }
        }
    }
    if (current != stored) Detail("Saved profile requires EOS R6 Mark III")
}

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
        WindowsDropdownPopup(photoViewport, position, dismiss, menu)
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
    showFullLabel: Boolean = false, onClick: () -> Unit,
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
            if (selected) {
                Text("✓", color = colors.primary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun FileDetail(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Detail(label) }
        Text(value, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun FullLabelTooltip(label: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
        focusable = false,
        content = content,
    )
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
        if (DockPanel.Filmstrip !in workspace.layout.hiddenDocks) Filmstrip(state, height, viewport)
    }
}

@Composable
private fun Filmstrip(state: EditorState, height: Dp, viewport: Container) {
    val stripState = rememberLazyListState()
    val selection = state.selected?.let { "${state.selectedIndex}:${it.id}" }
    var revealedSelection by rememberSaveable { mutableStateOf<String?>(null) }
    val photoHeight = height - 39.dp
    var editMenuRequest by remember { mutableStateOf(0) }
    var organizationRequest by remember { mutableStateOf(0) }
    var organizationPhoto by remember { mutableStateOf<Photo?>(null) }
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
            val index = state.selectedIndex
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
            val photoId = state.selected?.id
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
                    ContextMenuArea(items = {
                        listOf(
                            ContextMenuItem("Labels and tags…") {
                                organizationPhoto = photo
                                organizationRequest++
                            },
                            ContextMenuItem("Transfer edits…") {
                                state.select(index)
                                editMenuRequest++
                            },
                        )
                    }, enabled = photo.editable && !state.cropping) {
                        FilmstripPhoto(state, photo, index == state.selectedIndex, photoHeight) {
                            state.select(index)
                        }
                    }
                }
            }
            FilmstripStep(state, 1)
        }
        Row(Modifier.fillMaxWidth().height(28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            state.selected?.let { FilmstripRating(state, it) }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Box(Modifier.fillMaxWidth().height(scrollbar.thickness).clip(scrollbar.shape).background(colors.background))
                HorizontalScrollbar(
                    adapter = rememberScrollbarAdapter(stripState),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Filmstrip scroll bar" },
                    style = scrollbar,
                )
            }
            OrganizePhotosMenu(state, listOfNotNull(organizationPhoto), viewport, openRequest = organizationRequest, showTrigger = false)
            EditMenu(state, viewport, openRequest = editMenuRequest, showTrigger = false)
        }
    }
}

@Composable
private fun FilmstripStep(state: EditorState, direction: Int) {
    val enabled = !state.cropping && state.canStep(direction)
    val label = if (direction < 0) "Previous photo" else "Next photo"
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
private fun FilmstripPhoto(state: EditorState, photo: Photo, selected: Boolean, height: Dp, onSelect: () -> Unit) {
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
    val outline = if (selected || focused) colors.primary else colors.outlineVariant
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
        if (rating > 0 || flag != PhotoFlag.None || state.organizationOf(photo).color != PhotoColorLabel.None) {
            Row(Modifier.align(Alignment.TopEnd).background(matte.copy(alpha = 0.8f)).padding(horizontal = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                ColorLabelDot(state.organizationOf(photo).color)
                FlagBadge(flag)
                if (rating > 0) Detail("$rating★", numeric = true)
            }
        }
        if (hovered || focused) {
            Text(photo.name, Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(matte.copy(alpha = 0.8f)).padding(horizontal = 3.dp),
                color = colors.onSurface, style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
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
            FlagBadge(flag)
            if (rating > 0) Detail("$rating★", numeric = true)
        }
    }
}

@Composable
private fun FlagBadge(flag: PhotoFlag) {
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
        Modifier.height(25.dp).clip(shape)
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

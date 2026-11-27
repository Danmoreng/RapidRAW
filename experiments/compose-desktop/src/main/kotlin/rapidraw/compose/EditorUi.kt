package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.awt.AWTEvent
import java.awt.Container
import java.awt.Cursor
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent as AwtKeyEvent
import java.awt.event.MouseEvent
import java.util.Locale
import kotlin.io.path.name
import kotlin.math.roundToInt
import kotlinx.coroutines.withContext

private val matte = Color(photoMatteChannel, photoMatteChannel, photoMatteChannel)
private val panelHandleWidth = 10.dp
private val minimumLibraryWidth = 132.dp
private val minimumAdjustmentWidth = 146.dp
private val minimumPreviewWidth = 300.dp

@Composable
internal fun EditorScreen(
    state: EditorState,
    viewport: NativeViewport,
    chooseFolder: () -> Unit,
    chooseExportFolder: (ExportOptions) -> Unit,
) {
    IslandsTheme {
        val colors = MaterialTheme.colorScheme
        var showExport by remember { mutableStateOf(false) }
        Column(
            modifier = Modifier.fillMaxSize().background(colors.background).padding(6.dp)
                .onPreviewKeyEvent {
                    if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val key = it.key
                    when {
                        state.cropping && key == Key.Escape -> state.cancelCrop()
                        state.pickingWhiteBalance && key == Key.Escape -> state.toggleWhiteBalancePicker()
                        state.cropping && key == Key.Enter -> state.applyCrop()
                        !showExport && key == Key.PageUp && state.canStep(-1) -> state.step(-1)
                        !showExport && key == Key.PageDown && state.canStep(1) -> state.step(1)
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Island(Modifier.fillMaxWidth(), padding = 4.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    PanelTitle("RapidRAW")
                    if (state.pixels != null) {
                        Action(if (state.before) "After" else "Before", state::toggleBefore,
                            enabled = !state.camera && !state.cropping, selected = state.before)
                        if (state.selected?.format == PhotoFormat.Raw && state.selected?.raster != null && state.pixels is DevelopedRaw) {
                            Action(if (state.camera) "Developed RAW" else "Camera JPEG", state::toggleCamera,
                                enabled = !state.cropping, selected = state.camera)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Action("↶", state::undo, enabled = !state.cropping && state.session?.canUndo == true, description = "Undo")
                    Action("↷", state::redo, enabled = !state.cropping && state.session?.canRedo == true, description = "Redo")
                    EditMenu(state, viewport.component)
                    Action("Save", state::save, enabled = state.canSave)
                    Action("Export…", { showExport = true }, enabled = state.canExport)
                    Action("Open folder…", chooseFolder, primary = true)
                }
            }
            EditorPanels(state, viewport, Modifier.weight(1f).fillMaxWidth())
            Filmstrip(state, Modifier.fillMaxWidth())
            state.exportProgress?.let { progress -> ExportStatus(progress, state.exportCancelling, state::cancelExport) }
            state.notice?.let { Detail(it) }
        }
        if (showExport && state.canExport) {
            ExportDialog(state.exportOptions, state.exportCount, close = { showExport = false }) { options ->
                showExport = false
                chooseExportFolder(options)
            }
        }
    }
}

@Composable
private fun EditorPanels(
    state: EditorState, viewport: NativeViewport, modifier: Modifier,
) {
    var requestedLibraryWidth by remember { mutableStateOf(190.dp) }
    var requestedAdjustmentWidth by remember { mutableStateOf(208.dp) }

    BoxWithConstraints(modifier) {
        val minimumPanelsWidth = minimumLibraryWidth + minimumAdjustmentWidth
        val availablePanelsWidth = (maxWidth - minimumPreviewWidth - panelHandleWidth * 2)
            .coerceAtLeast(minimumPanelsWidth)
        val extraLibrary = requestedLibraryWidth - minimumLibraryWidth
        val extraAdjustments = requestedAdjustmentWidth - minimumAdjustmentWidth
        val requestedExtra = extraLibrary + extraAdjustments
        val availableExtra = availablePanelsWidth - minimumPanelsWidth
        val scale = if (requestedExtra > availableExtra) availableExtra / requestedExtra else 1f
        val libraryWidth = minimumLibraryWidth + extraLibrary * scale
        val adjustmentWidth = minimumAdjustmentWidth + extraAdjustments * scale
        val startResize = {
            requestedLibraryWidth = libraryWidth
            requestedAdjustmentWidth = adjustmentWidth
        }

        Row(Modifier.fillMaxSize()) {
            LibraryPanel(state, viewport.component, Modifier.width(libraryWidth).fillMaxHeight())
            PanelHandle("Resize library", startResize) { delta ->
                val limit = (availablePanelsWidth - requestedAdjustmentWidth).coerceAtLeast(minimumLibraryWidth)
                requestedLibraryWidth = (requestedLibraryWidth + delta)
                    .coerceIn(minimumLibraryWidth, limit)
            }
            PreviewPanel(state, viewport, Modifier.weight(1f).fillMaxHeight())
            PanelHandle("Resize adjustments", startResize) { delta ->
                val limit = (availablePanelsWidth - requestedLibraryWidth).coerceAtLeast(minimumAdjustmentWidth)
                requestedAdjustmentWidth = (requestedAdjustmentWidth - delta)
                    .coerceIn(minimumAdjustmentWidth, limit)
            }
            AdjustmentPanel(state, viewport, Modifier.width(adjustmentWidth).fillMaxHeight())
        }
    }
}

@Composable
private fun PanelHandle(label: String, startResize: () -> Unit, resizeBy: (Dp) -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val dragged by interactions.collectIsDraggedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val density = LocalDensity.current
    val drag = rememberDraggableState { pixels -> resizeBy(with(density) { pixels.toDp() }) }
    val cursor = remember { PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)) }
    val colors = MaterialTheme.colorScheme

    Box(
        modifier = Modifier.width(panelHandleWidth).fillMaxHeight()
            .semantics { contentDescription = label }
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onKeyEvent false
                val delta = when (it.key) {
                    Key.DirectionLeft -> (-12).dp
                    Key.DirectionRight -> 12.dp
                    else -> return@onKeyEvent false
                }
                startResize()
                resizeBy(delta)
                true
            }
            .focusable(interactionSource = interactions)
            .pointerHoverIcon(cursor)
            .hoverable(interactions)
            .draggable(
                state = drag,
                orientation = Orientation.Horizontal,
                interactionSource = interactions,
                onDragStarted = { startResize() },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(2.dp, 26.dp).clip(RoundedCornerShape(1.dp))
                .background(if (hovered || dragged || focused) colors.primary else colors.outline),
        )
    }
}

@Composable
private fun LibraryPanel(state: EditorState, photoViewport: Container, modifier: Modifier) {
    Island(modifier, padding = 7.dp, spacing = 4.dp) {
        val folder = state.folder
        if (folder == null) {
            PanelTitle("Library")
            Detail("Open a photo folder to begin.")
            return@Island
        }
        val colors = MaterialTheme.colorScheme
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                .background(colors.surfaceVariant).padding(horizontal = 7.dp, vertical = 4.dp),
        ) {
            Text(folder.name.ifBlank { folder.toString() }, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Detail(when {
                state.minimumRating != 0 -> "${state.photos.size} / ${state.folderPhotoCount} photos"
                state.photos.size == 1 -> "1 photo"
                else -> "${state.photos.size} photos"
            })
        }
        if (state.folderPhotoCount > 0) RatingFilter(state, photoViewport)
        val listState = rememberLazyListState()
        LaunchedEffect(state.selectedIndex) {
            if (state.selectedIndex >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == state.selectedIndex }) {
                listState.scrollToItem(state.selectedIndex)
            }
        }
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            itemsIndexed(state.photos, key = { _, photo -> photo.path.toString() }) { index, photo ->
                val selected = index == state.selectedIndex
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp))
                        .background(if (selected) colors.primary.copy(alpha = 0.15f) else Color.Transparent)
                        .selectable(selected, role = Role.Tab, onClick = { state.select(index) })
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val marked = photo.path in state.marked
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
                        photo.name, modifier = Modifier.weight(1f), color = colors.onSurface,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    val rating = state.ratingOf(photo)
                    if (rating > 0) Detail("$rating★", numeric = true)
                    Text(photo.format.label, style = MaterialTheme.typography.labelMedium,
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun RatingFilter(state: EditorState, photoViewport: Container) {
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
private fun PreviewPanel(state: EditorState, viewport: NativeViewport, modifier: Modifier) {
    Island(modifier, padding = 5.dp, spacing = 3.dp) {
        val photo = state.selected
        val message = state.gpuError ?: state.message
        val crop = state.cropDraft
        Row(
            modifier = Modifier.fillMaxWidth().height(25.dp).padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val title = photo?.name ?: if (state.pattern) "GPU test pattern" else "Preview"
            PanelTitle(title, Modifier.weight(1f), overflow = TextOverflow.MiddleEllipsis)
            if (crop != null) {
                Action("Cancel", state::cancelCrop, description = "Cancel crop")
                Action("Apply", state::applyCrop, primary = true, description = "Apply crop")
            } else {
                if (state.canZoom) ZoomMenu(state, viewport.component)
                if (state.canAdjust) {
                    Action(if (state.guides) "Hide grid" else "Show grid", state::toggleGuides, selected = state.guides)
                    if (state.session != null) Action("Crop", state::beginCrop)
                }
            }
        }
        if (crop != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Action("↶ 90°", { state.rotate(-1) }, description = "Rotate 90° counterclockwise")
                Action("↷ 90°", { state.rotate(1) }, description = "Rotate 90° clockwise")
                Spacer(Modifier.weight(1f))
                Box(Modifier.width(136.dp)) {
                    EditSlider("Straighten", crop.angle, -20f..20f,
                        String.format(Locale.ROOT, "%+.1f°", crop.angle), {}, state::straighten)
                }
            }
        }
        message?.let { Detail(it, error = state.gpuError != null) }
        Box(
            Modifier.weight(1f).fillMaxWidth().background(matte)
                .onGloballyPositioned { viewport.place(it.boundsInRoot()) },
        )
    }
}

@Composable
private fun ZoomMenu(state: EditorState, photoViewport: Container) {
    val zoom = state.viewTransform.zoom
    val label = if (zoom == 0f) "Fit" else "${(zoom * 100).roundToInt()}%"
    var expanded by remember(state.selected?.path) { mutableStateOf(false) }
    Box {
        Action("$label ▾", { expanded = true }, selected = expanded, description = "Zoom presets, current $label")
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier.width(76.dp)) {
            for ((name, scale) in listOf("Fit" to 0f, "25%" to 0.25f, "50%" to 0.5f, "100%" to 1f)) {
                EditorDropdownItem(name, selected = zoom == scale) {
                    state.setZoom(scale)
                    expanded = false
                }
            }
        }
    }
}

@Composable
private fun AdjustmentPanel(
    state: EditorState, viewport: NativeViewport, modifier: Modifier,
) {
    var detailOpen by remember { mutableStateOf(false) }
    Island(modifier, padding = 8.dp, spacing = 4.dp) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (state.pixels != null) {
                val histogram = viewport.histogram
                HistogramPlot(histogram)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Action("Clipping", state::toggleClipping, selected = state.clipping,
                        description = "Show clipped shadows in blue and highlights in red")
                    Spacer(Modifier.weight(1f))
                    if (histogram != null) {
                        val shadows = String.format(Locale.ROOT, "%.0f%%", histogram.clippedShadows)
                        val highlights = String.format(Locale.ROOT, "%.0f%%", histogram.clippedHighlights)
                        Box(Modifier.semantics { contentDescription = "Shadows clipped $shadows, highlights clipped $highlights" }) {
                            Detail("$shadows / $highlights", numeric = true)
                        }
                    }
                }
            }
            if (state.canAdjust) {
                val edit = state.edit
                val developed = state.pixels as? DevelopedRaw
                if (developed != null) {
                    RawProfileMenu(state, developed.hasCanonProfiles, viewport.component)
                }
                EditSlider("Exposure", edit.exposure, -5f..5f, String.format(Locale.ROOT, "%+.2f EV", edit.exposure),
                    state::finishEdit) { state.changeEdit(edit.copy(exposure = it)) }
                if (!state.pattern) {
                    if (developed != null) {
                        Action("White balance picker", state::toggleWhiteBalancePicker,
                            enabled = state.canPickWhiteBalance, selected = state.pickingWhiteBalance)
                        if (state.pickingWhiteBalance) Detail("Click a neutral area in the photo.")
                    }
                    EditSlider("Temperature", edit.temperature, -100f..100f, offset(edit.temperature), state::finishEdit) {
                        state.changeEdit(edit.copy(temperature = it))
                    }
                    EditSlider("Tint", edit.tint, -100f..100f, offset(edit.tint), state::finishEdit) {
                        state.changeEdit(edit.copy(tint = it))
                    }
                    EditSlider("Contrast", edit.contrast, -100f..100f, offset(edit.contrast), state::finishEdit) {
                        state.changeEdit(edit.copy(contrast = it))
                    }
                    EditSlider("Highlights", edit.highlights, -100f..100f, offset(edit.highlights), state::finishEdit) {
                        state.changeEdit(edit.copy(highlights = it))
                    }
                    EditSlider("Shadows", edit.shadows, -100f..100f, offset(edit.shadows), state::finishEdit) {
                        state.changeEdit(edit.copy(shadows = it))
                    }
                    EditSlider("Blacks", edit.blacks, -100f..100f, offset(edit.blacks), state::finishEdit) {
                        state.changeEdit(edit.copy(blacks = it))
                    }
                    EditSlider("Saturation", edit.saturation, -100f..100f, offset(edit.saturation), state::finishEdit) {
                        state.changeEdit(edit.copy(saturation = it))
                    }
                    ColorTools(state, viewport.component)
                    Action(if (detailOpen) "Detail ▾" else "Detail ▸", { detailOpen = !detailOpen },
                        selected = detailOpen, description = if (detailOpen) "Hide detail controls" else "Show detail controls")
                    if (detailOpen) {
                        EditSlider("Sharpening", edit.sharpening, 0f..100f, edit.sharpening.roundToInt().toString(),
                            state::finishEdit) { state.changeEdit(edit.copy(sharpening = it)) }
                        EditSlider("Luma noise reduction", edit.lumaNoiseReduction, 0f..100f, edit.lumaNoiseReduction.roundToInt().toString(),
                            state::finishEdit) { state.changeEdit(edit.copy(lumaNoiseReduction = it)) }
                    }
                    if (developed != null) LensPanel(state, developed.lens)
                    Action("Reset edits", state::reset,
                        enabled = !state.cropping && edit != Edit(rawProfile = edit.rawProfile))
                } else {
                    Action("Reset", state::reset, enabled = edit.exposure != 0f)
                }
            } else {
                PanelTitle("Adjustments")
                Detail(if (state.camera) "Camera JPEG reference" else "Select a photo to adjust the preview.")
            }

            val photo = state.selected
            if (photo != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                PanelTitle("File")
                FileDetail("Format", photo.format.label)
                state.previewLabel?.let { Detail(it) }
                state.pixels?.let { FileDetail("Source size", "${it.sourceWidth} × ${it.sourceHeight}") }
                val rating = state.session?.current?.rating
                if (rating != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        for (number in 1..5) {
                            Action(
                                if (number <= rating) "★" else "☆",
                                { state.rate(if (rating == number) 0 else number) },
                                selected = number <= rating,
                                description = "Rate $number stars",
                                horizontalPadding = 4.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportDialog(initial: ExportOptions, count: Int, close: () -> Unit, submit: (ExportOptions) -> Unit) {
    var format by remember { mutableStateOf(initial.format) }
    var size by remember { mutableStateOf(initial.longestEdge.takeIf { it > 0 }?.toString().orEmpty()) }
    var quality by remember { mutableStateOf(initial.jpegQuality) }
    val edge = size.toIntOrNull()
    val validSize = size.isEmpty() || (edge != null && edge > 0)
    AlertDialog(
        onDismissRequest = close,
        title = { PanelTitle(if (count == 1) "Export photo" else "Export $count photos") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Action("JPEG", { format = ExportFormat.Jpeg }, selected = format == ExportFormat.Jpeg)
                    Action("16-bit TIFF", { format = ExportFormat.Tiff }, selected = format == ExportFormat.Tiff)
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
                if (format == ExportFormat.Jpeg) {
                    EditSlider("JPEG quality", quality.toFloat(), 1f..100f, quality.toString(), {}) {
                        quality = it.roundToInt()
                    }
                }
            }
        },
        confirmButton = {
            Action("Choose folder…", { submit(ExportOptions(format, edge ?: 0, quality)) },
                enabled = validSize, primary = true)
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
    var expanded by remember { mutableStateOf(false) }
    Action(if (expanded) "Lens correction ▾" else "Lens correction ▸", { expanded = !expanded }, selected = expanded)
    if (expanded) {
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
}

private fun millimeters(value: Float): String = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

@Composable
private fun RawProfileMenu(state: EditorState, hasCanonProfiles: Boolean, photoViewport: Container) {
    val stored = state.edit.rawProfile
    val current = if (stored.canon && !hasCanonProfiles) RawProfile.Basic else stored
    var expanded by remember(state.selected?.path) { mutableStateOf(false) }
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
            if (hasCanonProfiles) {
                Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) { Detail("Experimental Canon matches") }
            }
        }
    }
    if (current.canon) Detail("Experimental Canon match")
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
    val dismiss by rememberUpdatedState(onDismiss)
    if (expanded) {
        DisposableEffect(photoViewport) {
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
                keyboard.removeKeyEventDispatcher(escape)
                toolkit.removeAWTEventListener(photoPress)
            }
        }
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 0.dp,
        content = content,
    )
}

@Composable
internal fun EditorDropdownItem(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(label, style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
        },
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.height(32.dp).semantics { this.selected = selected },
        contentPadding = PaddingValues(horizontal = 8.dp),
    )
}

internal fun offset(value: Float): String = String.format(Locale.ROOT, "%+.0f", value)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditSlider(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, formatted: String,
    onFinished: () -> Unit, onChanged: (Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.bodyMedium)
            Detail(formatted, numeric = true)
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            Slider(
                value = value.coerceIn(range), valueRange = range,
                onValueChange = onChanged, onValueChangeFinished = onFinished,
                modifier = Modifier.fillMaxWidth().height(22.dp).semantics { contentDescription = label },
                thumb = {
                    Box(Modifier.size(8.dp, 13.dp).clip(RoundedCornerShape(3.dp)).background(colors.primary))
                },
                track = { slider ->
                    Canvas(Modifier.fillMaxWidth().height(3.dp)) {
                        val fraction = (slider.value - range.start) / (range.endInclusive - range.start)
                        val middle = Offset(size.width / 2f, center.y)
                        drawLine(colors.outline, Offset(0f, center.y), Offset(size.width, center.y), size.height,
                            cap = StrokeCap.Round)
                        drawLine(colors.primary, middle, Offset(size.width * fraction, center.y), size.height,
                            cap = StrokeCap.Round)
                    }
                },
            )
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
private fun Filmstrip(state: EditorState, modifier: Modifier) {
    if (state.photos.isEmpty()) return
    Island(modifier, padding = 4.dp) {
        val stripState = rememberLazyListState()
        LaunchedEffect(state.selectedIndex) {
            if (state.selectedIndex >= 0 && stripState.layoutInfo.visibleItemsInfo.none { it.index == state.selectedIndex }) {
                stripState.scrollToItem(state.selectedIndex)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                state = stripState,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                itemsIndexed(state.photos, key = { _, photo -> photo.path.toString() }) { index, photo ->
                    Thumbnail(photo, index == state.selectedIndex, onSelect = { state.select(index) })
                }
            }
            Action("‹", { state.step(-1) }, enabled = state.canStep(-1), description = "Previous photo, Page Up")
            Detail("${state.selectedIndex + 1} / ${state.photos.size}", numeric = true)
            Action("›", { state.step(1) }, enabled = state.canStep(1), description = "Next photo, Page Down")
        }
    }
}

@Composable
private fun Thumbnail(photo: Photo, selected: Boolean, onSelect: () -> Unit) {
    val raster = photo.raster
    val bitmap by produceState<ImageBitmap?>(null, raster) {
        value = raster?.let {
            withContext(thumbnailDispatcher) {
                try {
                    loadThumbnail(it).toComposeImageBitmap()
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    Column(
        Modifier.width(124.dp).clip(shape)
            .background(if (selected) colors.primary.copy(alpha = 0.12f) else colors.surfaceVariant)
            .border(1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
            .selectable(selected, role = Role.Tab, onClick = onSelect).padding(2.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(3.dp)).background(matte),
            contentAlignment = Alignment.Center,
        ) {
            val image = bitmap
            if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            else Detail(photo.format.label)
        }
        Text(
            photo.name, Modifier.padding(horizontal = 2.dp),
            color = colors.onSurface, style = MaterialTheme.typography.bodySmall, maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
    }
}

@Composable
private fun PanelTitle(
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
private fun Detail(text: String, error: Boolean = false, numeric: Boolean = false) {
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
    Box(
        Modifier.height(25.dp).clip(shape)
            .background(if (primary) colors.primary else colors.surfaceVariant)
            .border(1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { description?.let { contentDescription = it } }
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        val tint = if (primary) colors.onPrimary else colors.onSurface
        Text(label, color = tint.copy(alpha = if (enabled) 1f else 0.4f), style = MaterialTheme.typography.labelMedium)
    }
}

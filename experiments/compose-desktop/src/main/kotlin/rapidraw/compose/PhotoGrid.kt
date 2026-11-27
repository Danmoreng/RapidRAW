package rapidraw.compose

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Container
import kotlin.io.path.name

@Composable
internal fun PhotoGrid(
    state: EditorState, workspace: WorkspaceUi, viewport: Container, modifier: Modifier,
    chooseFolder: () -> Unit, showExport: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    val table = workspace.layout.photoTable
    val count = state.marked.size.takeIf { it > 0 } ?: if (state.selected != null) 1 else 0
    Island(modifier.onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.key == Key.F && it.isCtrlPressed) {
            searchFocus.requestFocus()
            true
        } else false
    }, padding = 8.dp) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Action("Open folder…", chooseFolder)
                Text(state.folder?.name ?: "Library", color = colors.onSurface, style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.widthIn(max = 220.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val total = state.photos.size
                Text("${if (total == 1) "1 photo" else "$total photos"} · $count selected", color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                Action("Grid", { workspace.update { copy(photoTable = false) } }, selected = !table)
                Action("List", { workspace.update { copy(photoTable = true) } }, selected = table)
                Action("Editor", { state.showLibrary(false) }, enabled = state.selected != null)
                EditMenu(state, viewport)
                Action("Save all", state::saveAll, enabled = state.canSaveAll)
                Action("Export…", showExport, enabled = state.canExport)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                PhotoSearch(state, searchFocus)
                SortPhotosMenu(state, viewport)
                Action("Compare RAWs", state::beginCulling, enabled = state.canCullSelection)
                RatingFilter(state, viewport)
                GridFlagFilter(state, viewport)
                Action("Pick", { state.flagSelected(PhotoFlag.Pick) }, enabled = state.canApplyEdits)
                Action("Reject", { state.flagSelected(PhotoFlag.Reject) }, enabled = state.canApplyEdits)
                Action("Clear flag", { state.flagSelected(PhotoFlag.None) }, enabled = state.canApplyEdits)
            }
            val metadata = state.selected?.let(state::metadataOf)
            val capture = metadata?.let {
                listOfNotNull(it.settings.takeIf(String::isNotEmpty), it.captureLabel)
                    .joinToString(" · ")
            }.orEmpty()
            if (!table && capture.isNotEmpty()) Text(capture, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (workspace.layout.sources.isNotEmpty()) {
                    FolderSources(workspace, state.folder, { state.openFolder(it) },
                        Modifier.width(196.dp).fillMaxHeight().clip(RoundedCornerShape(6.dp))
                            .background(colors.background).padding(4.dp))
                }
                val content = Modifier.weight(1f).fillMaxHeight()
                when {
                    state.photos.isEmpty() -> Text(state.message ?: "Open a photo folder.", content,
                        color = colors.onSurfaceVariant)
                    table -> PhotoTable(state, focus, content)
                    else -> GalleryTiles(state, focus, content)
                }
            }
        }
    }
    LaunchedEffect(table) {
        if (state.photos.isNotEmpty()) focus.requestFocus()
    }
}

@Composable
private fun GalleryTiles(state: EditorState, focus: FocusRequester, modifier: Modifier) {
    val scroll = rememberLazyGridState()
    BoxWithConstraints(modifier) {
        val columns = ((maxWidth - 20.dp) / 178.dp).toInt().coerceAtLeast(1)
        val cellHeight = (((maxWidth - 20.dp) / columns) * 0.74f).coerceIn(105.dp, 260.dp)
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = scroll,
            modifier = Modifier.fillMaxSize().galleryNavigation(state, focus, columns),
            contentPadding = PaddingValues(end = 13.dp, bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(state.photos, key = { _, photo -> photo.id }) { index, photo ->
                var modifiers by remember { mutableStateOf(false to false) }
                Thumbnail(
                    state, photo,
                    photo.id in state.marked || (state.marked.isEmpty() && index == state.selectedIndex),
                    Modifier.height(cellHeight).captureSelectionModifiers(photo.id) { modifiers = it },
                    onOpen = {
                        state.selectInGrid(index)
                        state.showLibrary(false)
                    },
                    onSelect = {
                        state.selectInGrid(index, modifiers.first, modifiers.second)
                        modifiers = false to false
                    },
                )
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
    LaunchedEffect(state.selectedIndex, state.photos) {
        val index = state.selectedIndex
        if (index in state.photos.indices && scroll.layoutInfo.visibleItemsInfo.none { it.index == index }) {
            scroll.scrollToItem(index)
        }
    }
}

private fun Modifier.galleryNavigation(state: EditorState, focus: FocusRequester, columns: Int): Modifier =
    onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (event.key == Key.Enter) {
            state.showLibrary(false)
            return@onPreviewKeyEvent true
        }
        val delta = when (event.key) {
            Key.DirectionLeft -> -1
            Key.DirectionRight -> 1
            Key.DirectionUp -> -columns
            Key.DirectionDown -> columns
            else -> return@onPreviewKeyEvent false
        }
        if (!state.canStep(delta)) return@onPreviewKeyEvent false
        state.selectInGrid(state.selectedIndex + delta, event.isShiftPressed, event.isCtrlPressed)
        true
    }.focusRequester(focus).focusable()

private fun Modifier.captureSelectionModifiers(id: PhotoId, update: (Pair<Boolean, Boolean>) -> Unit): Modifier =
    pointerInput(id) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val keys = currentEvent.keyboardModifiers
            update(keys.isShiftPressed to keys.isCtrlPressed)
        }
    }

private fun photoColumnWeight(column: PhotoColumn): Float = when (column) {
    PhotoColumn.Name -> 2.0f
    PhotoColumn.Captured -> 1.6f
    PhotoColumn.Iso -> 0.65f
    else -> 1f
}

@Composable
private fun PhotoTable(state: EditorState, focus: FocusRequester, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberLazyListState()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 5.dp, end = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            for (column in PhotoColumn.entries) {
                val current = state.photoSort
                val active = current.column == column
                val arrow = if (current.descending) "↓" else "↑"
                Box(Modifier.weight(photoColumnWeight(column))) {
                    Action(if (active) "${column.label} $arrow" else column.label, {
                        state.sortPhotos(PhotoSort(column, descending = active && !current.descending))
                    }, selected = active, description = "Sort by ${column.label}",
                        horizontalPadding = 4.dp)
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(state = scroll, contentPadding = PaddingValues(end = 13.dp),
                modifier = Modifier.fillMaxSize().galleryNavigation(state, focus, 1),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                itemsIndexed(state.photos, key = { _, photo -> photo.id }) { index, photo ->
                    val metadata = state.metadataOf(photo)
                    val active = photo.id in state.marked || (state.marked.isEmpty() && index == state.selectedIndex)
                    var modifiers by remember { mutableStateOf(false to false) }
                    Row(
                        Modifier.fillMaxWidth().height(28.dp).clip(RoundedCornerShape(5.dp))
                            .background(if (active) colors.primary.copy(alpha = 0.15f) else Color.Transparent)
                            .captureSelectionModifiers(photo.id) { modifiers = it }
                            .combinedClickable(role = Role.Tab, onClick = {
                                state.selectInGrid(index, modifiers.first, modifiers.second)
                                modifiers = false to false
                            }, onDoubleClick = {
                                state.selectInGrid(index)
                                state.showLibrary(false)
                            }).semantics { selected = active }
                            .padding(horizontal = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (column in PhotoColumn.entries) {
                            val value = when (column) {
                                PhotoColumn.Name -> photo.name
                                PhotoColumn.Captured -> metadata?.captureLabel
                                PhotoColumn.Iso -> metadata?.iso?.toString()
                                PhotoColumn.Aperture -> metadata?.apertureLabel
                                PhotoColumn.Shutter -> metadata?.shutterLabel
                                PhotoColumn.FocalLength -> metadata?.focalLengthLabel
                            }
                            Text(value ?: "—", Modifier.weight(photoColumnWeight(column)),
                                color = if (column == PhotoColumn.Name) colors.onSurface else colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
    LaunchedEffect(state.selectedIndex, state.photos) {
        val index = state.selectedIndex
        if (index in state.photos.indices && scroll.layoutInfo.visibleItemsInfo.none { it.index == index }) {
            scroll.scrollToItem(index)
        }
    }
}

@Composable
private fun PhotoSearch(state: EditorState, focus: FocusRequester) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    val shape = RoundedCornerShape(6.dp)
    BasicTextField(
        state.photoSearch, state::searchPhotos,
        modifier = Modifier.width(151.dp).height(25.dp).clip(shape)
            .background(colors.surfaceVariant).border(1.dp, colors.outlineVariant, shape)
            .focusRequester(focus).semantics { contentDescription = "Search photos by filename" },
        singleLine = true,
        textStyle = style.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Box(Modifier.fillMaxSize().padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (state.photoSearch.isEmpty()) Text("Find filename", color = colors.onSurfaceVariant, style = style)
                field()
            }
        },
    )
}

@Composable
private fun SortPhotosMenu(state: EditorState, viewport: Container) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Action("Sort ▾", { expanded = true }, description = "Sort photos, ${state.photoSort.label}")
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(156.dp)) {
            for (sort in PhotoSort.choices) {
                EditorDropdownItem(sort.label, selected = sort == state.photoSort) {
                    state.sortPhotos(sort)
                    expanded = false
                }
            }
        }
    }
}

@Composable
private fun GridFlagFilter(state: EditorState, viewport: Container) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Action("${state.flagFilter.label} ▾", { expanded = true })
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(124.dp)) {
            for (flag in FlagFilter.entries) {
                EditorDropdownItem(flag.label, selected = flag == state.flagFilter) {
                    state.filterByFlag(flag)
                    expanded = false
                }
            }
        }
    }
}

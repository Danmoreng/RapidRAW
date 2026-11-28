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
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.HorizontalDivider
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
    chooseFolder: () -> Unit, relinkCatalog: (CatalogRoot) -> Unit, backupCatalog: () -> Unit,
    restoreCatalog: () -> Unit, chooseModel: () -> Unit, showExport: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    val table = workspace.layout.photoTable
    val contentSearch = state.semantic.visible
    var showFilters by remember { mutableStateOf(false) }
    Island(modifier.onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.key == Key.F && it.isCtrlPressed) {
            searchFocus.requestFocus()
            true
        } else false
    }, padding = 10.dp) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(
                Modifier.width(190.dp).fillMaxHeight().clip(RoundedCornerShape(7.dp))
                    .background(colors.background).padding(7.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Action("Open folder…", chooseFolder, enabled = !state.catalogImporting)
                    Action("Catalogue", { state.showCatalog(!state.catalogExpanded) }, selected = state.catalogExpanded)
                }
                FolderSources(workspace, state.folder, { state.openFolder(it) }, Modifier.fillMaxWidth().weight(1f))
            }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(state.folder?.name ?: "Gallery", color = colors.onSurface,
                            style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val total = if (contentSearch) state.semantic.photoResults.size else state.photos.size
                        val unit = if (contentSearch) "result" else "photo"
                        Detail(if (total == 1) "1 $unit" else "$total ${unit}s")
                    }
                    if (!contentSearch) GalleryViewMenu(workspace, viewport)
                }
                if (state.catalogExpanded) CatalogPanel(state, relinkCatalog, backupCatalog, restoreCatalog)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (contentSearch) SemanticQueryField(state.semantic, searchFocus, state::openSemanticPhoto)
                    else PhotoSearch(state, searchFocus)
                    Action("Content search", { state.semantic.show(!contentSearch) }, selected = contentSearch)
                    if (!contentSearch) SortPhotosMenu(state, viewport)
                    val active = activeGalleryFilters(state, contentSearch)
                    Action(if (active == 0) "Filters" else "Filters ($active)",
                        { showFilters = !showFilters }, selected = showFilters,
                        description = if (showFilters) "Hide gallery filters" else "Show gallery filters")
                }
                if (showFilters) GalleryFilters(state, viewport)
                if (contentSearch) SemanticControls(state, chooseModel)
                val content = Modifier.weight(1f).fillMaxWidth()
                when {
                    contentSearch -> SemanticResults(state, content)
                    state.photos.isEmpty() -> Text(state.message ?: "Open a photo folder.", content,
                        color = colors.onSurfaceVariant)
                    table -> PhotoTable(state, focus, content)
                    else -> GalleryTiles(state, focus, content)
                }
                if (!contentSearch && !table) {
                    state.selected?.let(state::metadataOf)?.let { metadata ->
                        val capture = listOfNotNull(metadata.settings.takeIf(String::isNotEmpty), metadata.captureLabel)
                            .joinToString(" · ")
                        if (capture.isNotEmpty()) {
                            Text(capture, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                GallerySelectionBar(state, viewport, showExport)
            }
        }
    }
    LaunchedEffect(table, contentSearch) {
        if (contentSearch) searchFocus.requestFocus()
        else if (state.photos.isNotEmpty()) focus.requestFocus()
    }
}

@Composable
private fun GalleryViewMenu(workspace: WorkspaceUi, viewport: Container) {
    val table = workspace.layout.photoTable
    var open by remember { mutableStateOf(false) }
    Box {
        Action(if (table) "List view ▾" else "Grid view ▾", { open = true }, selected = open)
        EditorDropdown(open, { open = false }, viewport, Modifier.width(140.dp)) {
            EditorDropdownItem("Grid view", selected = !table) {
                open = false
                workspace.update { copy(photoTable = false) }
            }
            EditorDropdownItem("List view", selected = table) {
                open = false
                workspace.update { copy(photoTable = true) }
            }
        }
    }
}

private fun activeGalleryFilters(state: EditorState, contentSearch: Boolean): Int {
    val capture = if (contentSearch || state.catalogRoot != null) state.captureFilter else CaptureMetadata()
    return listOf(state.minimumRating > 0, state.flagFilter != FlagFilter.All, state.colorFilter != null,
        capture.date != null, capture.camera != null, capture.lens != null).count { it }
}

@Composable
private fun GalleryFilters(state: EditorState, viewport: Container) {
    val search = state.semantic
    FlowRow(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background, RoundedCornerShape(6.dp))
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RatingFilter(state, viewport)
        GridFlagFilter(state, viewport)
        ColorLabelsFilter(state, viewport)
        if (search.visible || state.catalogRoot != null) {
            val choices = if (search.visible && !search.currentFolderOnly) search.captureChoices
                else state.folderCaptureChoices
            CaptureFilters(state, viewport, choices)
        }
        if (activeGalleryFilters(state, search.visible) > 0) {
            Action("Clear filters", state::clearGalleryFilters)
        }
    }
}

@Composable
private fun GallerySelectionBar(state: EditorState, viewport: Container, showExport: () -> Unit) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val search = state.semantic
        val selectedPhoto = if (search.visible) search.selected else state.selected
        val count = if (search.visible) {
            if (selectedPhoto == null) 0 else 1
        } else state.marked.size.takeIf { it > 0 } ?: if (selectedPhoto == null) 0 else 1
        val hidden = if (search.visible) 0 else state.marked.size - state.photos.count { it.id in state.marked }
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Detail(if (hidden == 0) "$count selected" else "$count selected ($hidden hidden)")
            if (search.visible) {
                selectedPhoto?.let { Action("Find similar", { search.findSimilar(it.id) }) }
            } else {
                Action("Compare photos", state::beginCulling, enabled = state.canCullSelection,
                    description = "Compare two to six selected photos")
                selectedPhoto?.takeIf { it.catalogVersion != null }?.let {
                    Action("Find similar", { search.findSimilar(it.id) })
                }
                GalleryFlagMenu(state, viewport)
                OrganizePhotosMenu(state, state.markedPhotos.ifEmpty { listOfNotNull(selectedPhoto) }, viewport)
                EditMenu(state, viewport)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Action("Open editor", {
                if (search.visible) selectedPhoto?.let(state::openSemanticPhoto) else state.showLibrary(false)
            }, enabled = selectedPhoto != null && !state.catalogImporting)
            if (!search.visible) Action("Export…", showExport, enabled = state.canExport, primary = true)
        }
    }
}

@Composable
private fun GalleryFlagMenu(state: EditorState, viewport: Container) {
    var open by remember { mutableStateOf(false) }
    val current = if (state.markedPhotos.isEmpty()) state.selected?.let(state::flagOf)
        else state.markedPhotos.map(state::flagOf).distinct().singleOrNull()
    Box {
        Action("Flag ▾", { open = true }, enabled = state.canApplyEdits, selected = open)
        EditorDropdown(open, { open = false }, viewport, Modifier.width(144.dp)) {
            for ((flag, label) in listOf(PhotoFlag.Pick to "Pick", PhotoFlag.Reject to "Reject", PhotoFlag.None to "Clear flag")) {
                EditorDropdownItem(label, selected = flag == current) {
                    open = false
                    state.flagSelected(flag)
                }
            }
        }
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
                    val organization = state.organizationOf(photo)
                    val active = photo.id in state.marked || (state.marked.isEmpty() && index == state.selectedIndex)
                    var modifiers by remember { mutableStateOf(false to false) }
                    Row(
                        Modifier.fillMaxWidth().height(if (organization.tags.isEmpty()) 28.dp else 38.dp).clip(RoundedCornerShape(5.dp))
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
                            val cell = Modifier.weight(photoColumnWeight(column))
                            if (column == PhotoColumn.Name) {
                                Column(cell) {
                                    Row(verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        ColorLabelDot(organization.color)
                                        Text(photo.name, color = colors.onSurface, style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (organization.tags.isNotEmpty()) Text(organization.tags.joinToString(" · "),
                                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            } else {
                                Text(value ?: "—", cell, color = colors.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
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
    val catalogue = state.catalogRoot != null
    BasicTextField(
        state.photoSearch, state::searchPhotos,
        modifier = Modifier.width(210.dp).height(25.dp).clip(shape)
            .background(colors.surfaceVariant).border(1.dp, colors.outlineVariant, shape)
            .focusRequester(focus).semantics {
                contentDescription = if (catalogue) "Search photos by filename, tag or EXIF"
                    else "Search photos by filename or tag"
            },
        singleLine = true,
        textStyle = style.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Box(Modifier.fillMaxSize().padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (state.photoSearch.isEmpty()) {
                    Text(if (catalogue) "Filename, tag, EXIF…" else "Find filename or tag",
                        color = colors.onSurfaceVariant, style = style)
                }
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

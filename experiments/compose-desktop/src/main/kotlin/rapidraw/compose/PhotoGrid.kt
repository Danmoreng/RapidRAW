package rapidraw.compose

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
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
    state: EditorState, workspace: WorkspaceUi, exportUi: ExportUi, viewport: Container, modifier: Modifier,
    chooseFolder: () -> Unit, relinkCatalog: (CatalogRoot) -> Unit, backupCatalog: () -> Unit,
    restoreCatalog: () -> Unit, showSettings: () -> Unit, chooseExportDestination: (List<Photo>, ExportOptions) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val searchFocus = remember { FocusRequester() }
    val table = workspace.layout.photoTable
    val thumbnailSize = workspace.layout.galleryThumbnailSize
    val contentSearch = state.semantic.visible
    val catalogue = state.catalogue
    val catalogueScope = catalogue.scope
    val metadataSearch = catalogueScope != null && !contentSearch
    val filters = CatalogFilters(null, state.minimumRating, state.flagFilter, state.colorFilter, state.captureFilter,
        catalogueScope?.album)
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
                LibraryPagePicker(workspace, exportUi::selectPage)
                val page = workspace.layout.libraryPage
                if (page == LibraryPage.Export) {
                    ExportPanel(state, exportUi, viewport, Modifier.fillMaxWidth().weight(1f), chooseExportDestination)
                } else if (page == LibraryPage.Info) {
                    val targets = when {
                        contentSearch -> listOfNotNull(state.semantic.selected)
                        catalogueScope != null -> catalogue.selection
                        else -> state.markedPhotos.ifEmpty { listOfNotNull(state.selected) }
                    }
                    PhotoInfoPanel(state, targets, viewport, Modifier.fillMaxWidth().weight(1f))
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Action("Open folder…", chooseFolder, enabled = !state.catalogImporting)
                        Action("Catalogue", { state.showCatalog(!state.catalogExpanded) }, selected = state.catalogExpanded)
                    }
                    CatalogueSources(state, viewport)
                    FolderSources(workspace, state.folder.takeIf { catalogueScope == null },
                        { state.openFolder(it) }, Modifier.fillMaxWidth().weight(1f))
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        val title = catalogue.activeAlbum?.name
                            ?: if (catalogueScope != null) "All catalogued photos" else state.folder?.name ?: "Gallery"
                        Text(title, color = colors.onSurface,
                            style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val total = when {
                            contentSearch -> state.semantic.photoResults.size
                            metadataSearch -> catalogue.photos.size
                            else -> state.photos.size
                        }
                        val unit = if (contentSearch || metadataSearch && catalogue.query.isNotBlank()) "result" else "photo"
                        val count = if (total == 1) "1 $unit" else "$total ${unit}s"
                        Detail(if (metadataSearch && catalogue.nextOffset != null) "$count loaded" else count)
                    }
                    if (catalogueScope == null && !contentSearch) {
                        SortPhotosMenu(state, viewport)
                    }
                    GalleryViewMenu(workspace, viewport, allowList = catalogueScope == null && !contentSearch)
                    EditorIconButton(EditorIcon.Settings, "Settings", showSettings)
                }
                if (state.catalogExpanded) CatalogPanel(state, relinkCatalog, backupCatalog, restoreCatalog)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val searchWidth = (maxWidth * 0.23f).coerceIn(135.dp, 240.dp)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        val search = state.semantic
                        if (contentSearch) SemanticQueryField(search, searchFocus, state::openCataloguePhoto, Modifier.width(searchWidth))
                        else PhotoSearch(state, searchFocus, Modifier.width(searchWidth))
                        if (contentSearch && (search.similar != null || search.query.isNotBlank())) {
                            Action("Reset", search::reset, description = "Reset content search and return to browsing")
                        } else {
                            Action("Content search", { search.show(!contentSearch) }, selected = contentSearch)
                        }
                        GalleryFilters(state, viewport, Modifier.weight(1f))
                    }
                }
                if (contentSearch) SemanticControls(state, showSettings)
                val content = Modifier.weight(1f).fillMaxWidth()
                when {
                    contentSearch -> SemanticResults(state, thumbnailSize, content)
                    metadataSearch -> CatalogueResults(state, thumbnailSize, focus, content)
                    state.photos.isEmpty() -> Text(state.message ?: "Open a photo folder.", content,
                        color = colors.onSurfaceVariant)
                    table -> PhotoTable(state, focus, content)
                    else -> GalleryTiles(state, thumbnailSize, focus, content)
                }
                if (catalogueScope == null && !contentSearch && !table) {
                    state.selected?.let(state::metadataOf)?.let { metadata ->
                        val capture = listOfNotNull(metadata.settings.takeIf(String::isNotEmpty), metadata.captureLabel)
                            .joinToString(" · ")
                        if (capture.isNotEmpty()) {
                            Text(capture, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                GallerySelectionBar(state, viewport) { exportUi.open() }
            }
        }
    }
    LaunchedEffect(Unit) { catalogue.refreshAlbums() }
    LaunchedEffect(metadataSearch) {
        if (metadataSearch) state.semantic.refresh()
        else catalogue.deactivate()
    }
    LaunchedEffect(metadataSearch, catalogue.query, filters, catalogue.revision, state.semantic.captureRevision) {
        if (metadataSearch) catalogue.search(filters, state.semantic.captureRevision)
    }
    LaunchedEffect(table, contentSearch, catalogueScope) {
        if (contentSearch || metadataSearch) searchFocus.requestFocus()
        else if (state.photos.isNotEmpty()) focus.requestFocus()
    }
}

@Composable
private fun GalleryViewMenu(workspace: WorkspaceUi, viewport: Container, allowList: Boolean) {
    val table = allowList && workspace.layout.photoTable
    var open by remember { mutableStateOf(false) }
    Box {
        Action(if (table) "List view ▾" else "Grid view ▾", { open = true }, selected = open)
        EditorDropdown(open, { open = false }, viewport, Modifier.width(170.dp)) {
            if (allowList) {
                EditorDropdownItem("Grid view", selected = !table) {
                    open = false
                    workspace.update { copy(photoTable = false) }
                }
                EditorDropdownItem("List view", selected = table) {
                    open = false
                    workspace.update { copy(photoTable = true) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            for (size in GalleryThumbnailSize.entries) {
                EditorDropdownItem(size.label, selected = !table && workspace.layout.galleryThumbnailSize == size) {
                    open = false
                    workspace.update { copy(photoTable = if (allowList) false else photoTable, galleryThumbnailSize = size) }
                }
            }
        }
    }
}

private fun hasGalleryFilters(state: EditorState): Boolean {
    val indexed = state.semantic.visible || state.catalogue.scope != null || state.catalogRoot != null
    val capture = if (indexed) state.captureFilter else CaptureMetadata()
    return state.minimumRating > 0 || state.flagFilter != FlagFilter.All || state.colorFilter != null ||
        capture != CaptureMetadata()
}

@Composable
private fun GalleryFilters(state: EditorState, viewport: Container, modifier: Modifier) {
    val search = state.semantic
    val scroll = rememberScrollState()
    Column(modifier) {
        Row(Modifier.fillMaxWidth().horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            RatingFilter(state, viewport)
            GridFlagFilter(state, viewport)
            ColorLabelsFilter(state, viewport)
            val choices = if (state.catalogue.scope != null || search.visible && !search.currentFolderOnly) search.captureChoices
                else state.folderCaptureChoices
            CaptureFilters(state, viewport, choices)
            if (search.visible && state.catalogue.scope == null && state.catalogRoot != null) {
                Action("Current folder", { search.limitToFolder(!search.currentFolderOnly) }, selected = search.currentFolderOnly)
            }
            if (hasGalleryFilters(state)) {
                EditorIconButton(EditorIcon.Cancel, "Clear gallery filters", state::clearGalleryFilters)
            }
        }
        if (scroll.maxValue > 0 && scroll.maxValue != Int.MAX_VALUE) {
            HorizontalScrollbar(rememberScrollbarAdapter(scroll), Modifier.fillMaxWidth(),
                style = LocalScrollbarStyle.current.copy(thickness = 5.dp))
        }
    }
}

@Composable
private fun GallerySelectionBar(state: EditorState, viewport: Container, showExport: () -> Unit) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val search = state.semantic
        val catalogue = state.catalogue
        val crossFolder = search.visible || catalogue.scope != null
        val pending = !search.visible && catalogue.scope != null && catalogue.loading && catalogue.nextOffset == null
        val selectedPhoto = when {
            search.visible -> search.selected.takeUnless { search.searching }
            pending -> null
            catalogue.scope != null -> catalogue.selected
            else -> state.selected
        }
        val targets = when {
            search.visible || pending -> listOfNotNull(selectedPhoto)
            catalogue.scope != null -> catalogue.selection
            else -> state.markedPhotos.ifEmpty { listOfNotNull(state.selected) }
        }
        val hidden = if (crossFolder) 0 else state.marked.size - state.photos.count { it.id in state.marked }
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Detail(if (hidden == 0) "${targets.size} selected" else "${targets.size} selected ($hidden hidden)")
            selectedPhoto?.takeIf { it.catalogVersion != null && it.available }?.let {
                Action("Find similar", { search.findSimilar(it.id) })
            }
            if (!crossFolder) {
                Action("Compare photos", state::beginCulling, enabled = state.canCullSelection,
                    description = "Compare two to six selected photos")
                GalleryFlagMenu(state, viewport)
                OrganizePhotosMenu(state, targets, viewport)
                EditMenu(state, viewport)
            } else if (!search.visible) {
                Action("Compare photos", state::beginCatalogueCulling,
                    enabled = targets.size in 2..maxComparisonPhotos && targets.all(Photo::editable) && !state.catalogImporting,
                    description = "Compare two to six selected photos")
            }
            AlbumSelectionMenu(catalogue, targets, viewport, state.catalogImporting)
            if (!search.visible && catalogue.scope != null && catalogue.nextOffset != null) {
                Action(if (catalogue.loading) "Loading…" else "Load more", catalogue::loadMore, enabled = !catalogue.loading)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Action("Open editor", {
                if (crossFolder) selectedPhoto?.let(state::openCataloguePhoto) else state.showLibrary(false)
            }, enabled = selectedPhoto != null && (!crossFolder || selectedPhoto.available) && !state.catalogImporting)
            Action("Export…", showExport, enabled = state.canExport, primary = true)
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
private fun GalleryTiles(state: EditorState, size: GalleryThumbnailSize, focus: FocusRequester, modifier: Modifier) {
    val scroll = rememberLazyGridState()
    BoxWithConstraints(modifier) {
        val columns = ((maxWidth - 20.dp) / size.width.dp).toInt().coerceAtLeast(1)
        val cellHeight = (((maxWidth - 20.dp) / columns) * 0.74f).coerceIn(88.dp, 260.dp)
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
    LaunchedEffect(state.selectedIndex, state.photos, size) {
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

internal fun Modifier.captureSelectionModifiers(id: PhotoId, update: (Pair<Boolean, Boolean>) -> Unit): Modifier =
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
private fun PhotoSearch(state: EditorState, focus: FocusRequester, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    val shape = RoundedCornerShape(6.dp)
    val allPhotos = state.catalogue.scope != null
    val catalogue = allPhotos || state.catalogRoot != null
    val query = if (allPhotos) state.catalogue.query else state.photoSearch
    BasicTextField(
        query, if (allPhotos) state.catalogue::type else state::searchPhotos,
        modifier = modifier.height(25.dp).clip(shape)
            .background(colors.surfaceVariant).border(1.dp, colors.outlineVariant, shape)
            .focusRequester(focus).onPreviewKeyEvent { event ->
                val photo = state.catalogue.selected
                if (allPhotos && photo?.available == true && !state.catalogue.loading &&
                    event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                    state.openCataloguePhoto(photo)
                    true
                } else false
            }.semantics {
                contentDescription = if (catalogue) "Search photos by filename, tag or EXIF"
                    else "Search photos by filename or tag"
            },
        singleLine = true,
        textStyle = style.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Box(Modifier.fillMaxSize().padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(if (catalogue) "Filename, tag, EXIF…" else "Find filename or tag",
                        color = colors.onSurfaceVariant, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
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

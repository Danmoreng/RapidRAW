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
    val search = state.semantic
    val imageSearch = search.visible
    val catalogue = state.catalogue
    val catalogueScope = catalogue.scope
    val catalogueResults = state.usesCatalogueResults && !imageSearch
    val peoplePage = catalogueScope?.peoplePage?.takeUnless { imageSearch }
    val namedPerson = state.people.namedPerson(catalogue.query)
    val folder = catalogueScope?.folder ?: state.folder?.takeIf { catalogueScope == null && state.catalogRoot != null }
    val filters = CatalogFilters(folder, state.minimumRating, state.flagFilter, state.colorFilter, state.captureFilter,
        catalogueScope?.album, catalogueScope?.people.orEmpty(), catalogueScope?.confirmedOnly == true)
    val similarFilters = filters.copy(folder = folder.takeIf { search.currentFolderOnly || catalogueScope?.folder != null })
    val indexed = search.status?.indexed
    val vector = search.modelDirectory?.takeIf { search.runtimeReady && indexed != 0 }?.let {
        VectorSearch(it, state.processing.mode, indexed.takeUnless { search.indexing })
    }
    BoxWithConstraints(modifier.onPreviewKeyEvent {
        if (peoplePage == null && EditorShortcuts.FindPhotos.matches(it)) {
            searchFocus.requestFocus()
            true
        } else false
    }) {
        val limit = galleryLibraryWidthLimit(maxWidth)
        val width = (workspace.layout.libraryWidth?.dp ?: defaultLibraryWidth(maxWidth))
            .coerceIn(minimumLibraryWidth, limit)
        Row(Modifier.fillMaxSize()) {
            LibrarySidebar(state, workspace, exportUi, viewport, Modifier.width(width).fillMaxHeight(), {
                when {
                    imageSearch -> listOfNotNull(search.selected)
                    catalogueResults -> catalogue.selection
                    else -> state.markedPhotos.ifEmpty { listOfNotNull(state.selected) }
                }
            }, chooseExportDestination) {
                SourcesPanel(state, workspace, viewport, chooseFolder, Modifier.fillMaxWidth().weight(1f))
            }
            DockHandle(DockPanel.Library, workspace, Modifier.width(dockHandleSize).fillMaxHeight(),
                width, minimumLibraryWidth..limit, allowCollapse = false) { changed ->
                workspace.update { copy(libraryWidth = changed.value) }
            }
            Island(Modifier.weight(1f).fillMaxHeight().padding(top = 6.dp, end = 6.dp, bottom = 6.dp),
                padding = 7.dp, spacing = 8.dp) {
                if (peoplePage != null) {
                    PeoplePanel(state, peoplePage, viewport)
                    return@Island
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        val title = catalogue.activeAlbum?.name ?: catalogueScope?.folder?.name ?: when {
                            filters.people.size > 1 -> "Photos with all ${filters.people.size} people"
                            filters.people.isNotEmpty() -> state.people.groups.firstOrNull { it.id in filters.people }?.label
                            else -> null
                        }
                            ?: if (catalogueScope != null) "All catalogued photos" else state.folder?.name ?: "Gallery"
                        Text(title, color = colors.onSurface,
                            style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val total = when {
                            imageSearch -> search.photoResults.size
                            catalogueResults -> catalogue.photos.size
                            else -> state.photos.size
                        }
                        val unit = if (imageSearch || catalogue.query.isNotBlank()) "result" else "photo"
                        val count = if (total == 1) "1 $unit" else "$total ${unit}s"
                        Detail(if (catalogueResults && catalogue.nextOffset != null) "$count loaded" else count)
                    }
                    if (!catalogueResults && !imageSearch) {
                        SortPhotosMenu(state, viewport)
                    }
                    GalleryViewMenu(workspace, viewport, allowList = !catalogueResults && !imageSearch)
                    EditorIconButton(EditorIcon.Settings, "Settings", showSettings)
                }
                if (state.catalogExpanded) CatalogPanel(state, relinkCatalog, backupCatalog, restoreCatalog)
                if (filters.people.isNotEmpty()) PeopleFilters(state, filters)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val searchWidth = (maxWidth * 0.23f).coerceIn(135.dp, 240.dp)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        PhotoSearch(state, searchFocus, Modifier.width(searchWidth))
                        LaunchedEffect(imageSearch, catalogueScope) {
                            if (imageSearch || catalogueScope != null) searchFocus.requestFocus()
                        }
                        if (imageSearch || catalogue.query.isNotBlank()) {
                            EditorIconButton(EditorIcon.Cancel, "Clear search", {
                                if (imageSearch) search.reset() else state.searchPhotos("")
                            })
                        }
                        GalleryFilters(state, viewport, Modifier.weight(1f))
                    }
                }
                if (!imageSearch && (!catalogueResults || namedPerson == null) && catalogue.query.trim().length >= 2) {
                    PersonNameMatches(state, catalogue.query.trim())
                }
                if (imageSearch || catalogueResults && catalogue.query.isNotBlank() && namedPerson == null || search.indexing) {
                    SemanticControls(state, showSettings)
                } else if (catalogueResults && namedPerson != null) {
                    Detail("People · ${namedPerson.label}")
                } else if (catalogue.query.isNotBlank()) {
                    Detail("Photo content is searchable in indexed catalogue folders.")
                }
                val content = Modifier.weight(1f).fillMaxWidth()
                when {
                    imageSearch -> SemanticResults(state, thumbnailSize, content)
                    catalogueResults -> CatalogueResults(state, thumbnailSize, focus, content)
                    state.photos.isEmpty() -> Text(state.message ?: "Open a photo folder.", content,
                        color = colors.onSurfaceVariant)
                    table -> PhotoTable(state, focus, content)
                    else -> GalleryTiles(state, thumbnailSize, focus, content)
                }
                if (!catalogueResults && !imageSearch && !table) {
                    state.selected?.let(state::metadataOf)?.let { metadata ->
                        val capture = listOfNotNull(metadata.settings.takeIf(String::isNotEmpty), metadata.captureLabel)
                            .joinToString(" · ")
                        if (capture.isNotEmpty()) {
                            Text(capture, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                val context = LocalPhotoContext.current
                GallerySelectionBar(state) {
                    context.dismiss()
                    exportUi.open()
                }
            }
        }
    }
    LaunchedEffect(search) { search.refresh() }
    LaunchedEffect(catalogueResults, peoplePage, catalogue.query, filters, catalogue.revision, search.captureRevision, vector, namedPerson?.id) {
        if (catalogueResults && peoplePage == null) catalogue.search(filters, search.captureRevision, vector, namedPerson?.id)
        else catalogue.deactivate()
    }
    LaunchedEffect(search.similar, similarFilters, catalogue.revision, search.captureRevision,
        indexed.takeUnless { search.indexing }) {
        if (imageSearch) search.request(similarFilters)
    }
    LaunchedEffect(table, imageSearch, catalogueScope) {
        if (peoplePage != null) return@LaunchedEffect
        if (!imageSearch && catalogueScope == null && state.photos.isNotEmpty()) focus.requestFocus()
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
    return state.minimumRating > 0 || state.flagFilter != FlagFilter.All || state.colorFilter != null ||
        state.captureFilter != CaptureMetadata()
}

@Composable
private fun GalleryFilters(state: EditorState, viewport: Container, modifier: Modifier) {
    val search = state.semantic
    val scroll = rememberScrollState()
    val scope = state.catalogue.scope
    val choices = if (scope?.folder == null && (scope != null || search.visible && !search.currentFolderOnly))
        search.captureChoices else state.folderCaptureChoices
    val activeCount = ExposureFilter.entries.count { it.selected(state.captureFilter) != null }
    LaunchedEffect(activeCount) { scroll.scrollTo(0) }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        AddExposureFilter(state, viewport, choices)
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ActiveExposureFilters(state, viewport, choices)
                RatingFilter(state, viewport)
                GridFlagFilter(state, viewport)
                ColorLabelsFilter(state, viewport)
                CaptureFilters(state, viewport, choices)
                if (search.visible && state.catalogue.scope == null && state.catalogRoot != null) {
                    CompactCheckOption("Current folder", search.currentFolderOnly, search::limitToFolder, modifier = Modifier)
                }
            }
            if (scroll.maxValue > 0 && scroll.maxValue != Int.MAX_VALUE) {
                HorizontalScrollbar(rememberScrollbarAdapter(scroll), Modifier.fillMaxWidth(),
                    style = LocalScrollbarStyle.current.copy(thickness = 5.dp))
            }
        }
        if (hasGalleryFilters(state)) {
            EditorIconButton(EditorIcon.Cancel, "Clear gallery filters", state::clearGalleryFilters)
        }
    }
}

@Composable
private fun GallerySelectionBar(state: EditorState, showExport: () -> Unit) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val search = state.semantic
        val catalogue = state.catalogue
        val crossFolder = search.visible || state.usesCatalogueResults
        val pending = !search.visible && state.usesCatalogueResults && catalogue.loading && catalogue.nextOffset == null
        val selectedPhoto = when {
            search.visible -> search.selected.takeUnless { search.searching }
            pending -> null
            state.usesCatalogueResults -> catalogue.selected
            else -> state.selected
        }
        val targets = when {
            search.visible || pending -> listOfNotNull(selectedPhoto)
            state.usesCatalogueResults -> catalogue.selection
            else -> state.markedPhotos.ifEmpty { listOfNotNull(state.selected) }
        }
        val hidden = if (crossFolder) 0 else state.marked.size - state.photos.count { it.id in state.marked }
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Detail(if (hidden == 0) "${targets.size} selected" else "${targets.size} selected ($hidden hidden)")
            if (state.copiedEdits != null && targets.isNotEmpty()) {
                val photoContext = LocalPhotoContext.current
                Action("Paste edits…", { photoContext.paste(targets) }, enabled = state.canModifyPhotos(targets))
            }
            if (!crossFolder) {
                Action("Compare photos", state::beginCulling, enabled = state.canCullSelection,
                    description = "Compare two to six selected photos")
            } else if (!search.visible) {
                Action("Compare photos", state::beginCatalogueCulling,
                    enabled = targets.size in 2..maxComparisonPhotos && targets.all(Photo::editable) && !state.catalogImporting,
                    description = "Compare two to six selected photos")
            }
            if (!search.visible) {
                Action("Review series", state::beginSeries,
                    enabled = targets.size - hidden >= 2 && state.canChangePhotoEdits && !pending,
                    description = "Group similar originals and compare faces and focus")
            }
            if (!search.visible && state.usesCatalogueResults) {
                if (catalogue.matchesPending) {
                    Action("Refresh matches", catalogue::invalidate, enabled = !catalogue.loading,
                        description = "Reload the first page with newly indexed photos")
                } else if (catalogue.nextOffset != null) {
                    Action(if (catalogue.loading) "Loading…" else "Load more", catalogue::loadMore, enabled = !catalogue.loading)
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val context = LocalPhotoContext.current
            EditorIconButton(EditorIcon.Trash, "Move to trash… (${EditorShortcuts.Trash.hint})",
                { context.trash() }, enabled = state.trashTargets().isNotEmpty())
            Action("Open editor", {
                if (crossFolder) selectedPhoto?.let(state::openCataloguePhoto) else state.showLibrary(false)
            }, enabled = selectedPhoto != null && (!crossFolder || selectedPhoto.available) && !state.catalogImporting)
            Action("Export…", showExport, enabled = state.canExport, primary = true)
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
        if (EditorShortcuts.OpenPhoto.matches(event)) {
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
                    val open = {
                        state.selectInGrid(index)
                        state.showLibrary(false)
                    }
                    PhotoContextArea(photo, open) {
                        Row(
                            Modifier.fillMaxWidth().height(if (organization.tags.isEmpty()) 28.dp else 38.dp).clip(RoundedCornerShape(5.dp))
                                .background(if (active) colors.primary.copy(alpha = 0.15f) else Color.Transparent)
                                .captureSelectionModifiers(photo.id) { modifiers = it }
                                .combinedClickable(role = Role.Tab, onClick = {
                                    state.selectInGrid(index, modifiers.first, modifiers.second)
                                    modifiers = false to false
                                }, onDoubleClick = open).semantics { selected = active }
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
    val search = state.semantic
    val similar = search.similar?.let { "Similar to ${it.name}" }
    CompactTextField(
        if (similar == null) state.catalogue.query else "", state::searchPhotos,
        label = similar ?: "Search photos",
        modifier = modifier.focusRequester(focus).onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Enter && state.activeShortcutPhoto()?.available == true) {
                state.openActiveGalleryPhoto()
                true
            } else false
        },
        placeholder = similar ?: "Subject, filename, tag…",
        emphasizePlaceholder = similar != null,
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

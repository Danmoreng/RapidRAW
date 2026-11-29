package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Container

private data class AlbumNameEdit(val album: CatalogueAlbum? = null)

@Composable
internal fun CatalogueSources(state: EditorState, viewport: Container, query: String) {
    val browser = state.catalogue
    val colors = MaterialTheme.colorScheme
    var editingName by remember { mutableStateOf<AlbumNameEdit?>(null) }
    var deleting by remember { mutableStateOf<CatalogueAlbum?>(null) }
    var options by remember { mutableStateOf(false) }
    val album = browser.activeAlbum
    val canChange = !browser.albumBusy && !state.catalogImporting
    val albums = browser.albums.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Albums", Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        Action("+", { editingName = AlbumNameEdit() }, enabled = canChange, description = "Create album")
        if (album != null) {
            Box {
                Action("⋯", { options = true }, enabled = canChange, description = "Manage selected album")
                EditorDropdown(options, { options = false }, viewport, Modifier) {
                    EditorDropdownItem("Rename album…", selected = false) {
                        options = false
                        editingName = AlbumNameEdit(album)
                    }
                    EditorDropdownItem("Delete album…", selected = false) {
                        options = false
                        editingName = null
                        deleting = album
                    }
                }
            }
        }
    }
    editingName?.let { draft -> AlbumNameFields(browser, draft.album, close = { editingName = null }) }
    if (albums.isNotEmpty()) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 150.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(albums, key = CatalogueAlbum::id) { entry ->
                val active = entry.id == album?.id
                Row(Modifier.fillMaxWidth().height(25.dp).clip(RoundedCornerShape(4.dp))
                    .background(if (active) colors.surfaceVariant else colors.background)
                    .clickable(role = Role.Button) {
                        state.showLibrary(true)
                        browser.browse(CatalogueScope(entry.id))
                    }
                    .semantics { selected = active }.padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(entry.name, Modifier.weight(1f), color = colors.onSurface,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Detail(entry.photos.toString())
                }
            }
        }
    }
    if (editingName == null && deleting == null) browser.albumError?.let { Detail(it, error = true) }
    deleting?.let { ConfirmAlbumDeletion(browser, it, close = { deleting = null }) }
}

@Composable
private fun AlbumNameFields(browser: CatalogueBrowser, album: CatalogueAlbum?, close: () -> Unit) {
    var name by remember(album) { mutableStateOf(album?.name.orEmpty()) }
    val nameFocus = remember { FocusRequester() }
    val valid = !browser.albumBusy && name.isNotBlank() && name.trim() != album?.name &&
        name.codePointCount(0, name.length) <= 96 && name.none(Char::isISOControl)
    val save = {
        if (album == null) browser.createAlbum(name, close)
        else browser.renameAlbum(album.id, name, close)
    }
    val title = if (album == null) "Create album" else "Rename album"
    PanelTitle(title)
    CompactTextField(name, { name = it }, "Album name", Modifier.fillMaxWidth().focusRequester(nameFocus)
        .onPreviewKeyEvent {
            if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when {
                it.key == Key.Escape && !browser.albumBusy -> close()
                it.key == Key.Enter && valid -> save()
                else -> return@onPreviewKeyEvent false
            }
            true
        }, enabled = !browser.albumBusy)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Action(title, save, enabled = valid, primary = true)
        Action("Cancel", close, enabled = !browser.albumBusy)
    }
    browser.albumError?.let { Detail(it, error = true) }
    LaunchedEffect(album) { nameFocus.requestFocus() }
}

@Composable
private fun ConfirmAlbumDeletion(browser: CatalogueBrowser, album: CatalogueAlbum, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!browser.albumBusy) close() },
        title = { Text("Delete album") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("Delete “${album.name}”? The photos will stay in the catalogue.")
                browser.albumError?.let { Detail(it, error = true) }
            }
        },
        confirmButton = {
            Action("Delete album", { browser.deleteAlbum(album.id, close) }, enabled = !browser.albumBusy, primary = true)
        },
        dismissButton = { Action("Cancel", close, enabled = !browser.albumBusy) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

@Composable
internal fun CatalogueResults(state: EditorState, size: GalleryThumbnailSize, focus: FocusRequester, modifier: Modifier) {
    val browser = state.catalogue
    if (browser.searchError != null || browser.photos.isEmpty() || browser.loading && browser.nextOffset == null) {
        val error = browser.searchError
        val label = when {
            error != null -> error
            browser.loading -> "Searching catalogue…"
            browser.query.isBlank() && browser.activeAlbum?.photos == 0 -> "Add photos from the gallery using the Album menu."
            browser.query.isBlank() -> "No photos match the current catalogue filters."
            else -> "No metadata matches. Try a filename, tag, camera, lens or capture date."
        }
        Column(modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Detail(label, error = error != null)
            if (error != null) Action("Retry", browser::invalidate)
        }
        return
    }
    val scroll = rememberLazyGridState()
    val selectionIndex = browser.photos.indexOfFirst { it.id == browser.selected?.id }
    BoxWithConstraints(modifier) {
        val columns = ((maxWidth + 6.dp) / size.width.dp).toInt().coerceAtLeast(1)
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns), state = scroll,
            modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val step = when (event.key) {
                    Key.DirectionLeft -> -1
                    Key.DirectionRight -> 1
                    Key.DirectionUp -> -columns
                    Key.DirectionDown -> columns
                    Key.Enter -> {
                        browser.selected?.let(state::openCataloguePhoto)
                        return@onPreviewKeyEvent true
                    }
                    else -> return@onPreviewKeyEvent false
                }
                val photo = browser.photos.getOrNull(selectionIndex + step) ?: return@onPreviewKeyEvent false
                browser.select(photo, extend = event.isShiftPressed, toggle = event.isCtrlPressed)
                true
            }.focusRequester(focus).focusable(),
            contentPadding = PaddingValues(bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(browser.photos, key = Photo::id) { photo ->
                var keys by remember { mutableStateOf(false to false) }
                val selected = photo.id in browser.marked || (browser.marked.isEmpty() && browser.selected?.id == photo.id)
                Thumbnail(state, photo, selected, Modifier.height(size.height.dp).captureSelectionModifiers(photo.id) { keys = it },
                    onOpen = { state.openCataloguePhoto(photo) },
                    onSelect = {
                        focus.requestFocus()
                        browser.select(photo, extend = keys.first, toggle = keys.second)
                        keys = false to false
                    })
            }
        }
        LaunchedEffect(selectionIndex, size) {
            if (selectionIndex >= 0 && scroll.layoutInfo.visibleItemsInfo.none { it.index == selectionIndex }) {
                scroll.scrollToItem(selectionIndex)
            }
        }
    }
}

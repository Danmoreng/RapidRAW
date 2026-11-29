package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.OutlinedTextField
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

private enum class AlbumAction { Create, Rename, Delete }

@Composable
internal fun CatalogueSources(state: EditorState, viewport: Container) {
    val browser = state.catalogue
    val colors = MaterialTheme.colorScheme
    var dialog by remember { mutableStateOf<AlbumAction?>(null) }
    var options by remember { mutableStateOf(false) }
    val album = browser.activeAlbum
    val canChange = !browser.albumBusy && !state.catalogImporting
    Action("All catalogued photos", { browser.browse(CatalogueScope()) },
        selected = browser.scope != null && browser.scope?.album == null)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Albums", Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        Action("+", { dialog = AlbumAction.Create }, enabled = canChange, description = "Create album")
        if (album != null) {
            Box {
                Action("⋯", { options = true }, enabled = canChange, description = "Manage selected album")
                EditorDropdown(options, { options = false }, viewport, Modifier) {
                    EditorDropdownItem("Rename album…", selected = false) {
                        options = false
                        dialog = AlbumAction.Rename
                    }
                    EditorDropdownItem("Delete album…", selected = false) {
                        options = false
                        dialog = AlbumAction.Delete
                    }
                }
            }
        }
    }
    if (browser.albums.isNotEmpty()) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 150.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(browser.albums, key = CatalogueAlbum::id) { entry ->
                val active = entry.id == album?.id
                Row(Modifier.fillMaxWidth().height(25.dp).clip(RoundedCornerShape(4.dp))
                    .background(if (active) colors.surfaceVariant else colors.background)
                    .clickable(role = Role.Button) { browser.browse(CatalogueScope(entry.id)) }
                    .semantics { selected = active }.padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(entry.name, Modifier.weight(1f), color = colors.onSurface,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Detail(entry.photos.toString())
                }
            }
        }
    }
    if (dialog == null) browser.albumError?.let { Detail(it, error = true) }
    dialog?.let { action ->
        EditAlbumDialog(browser, action, album, close = { dialog = null })
    }
}

@Composable
private fun EditAlbumDialog(browser: CatalogueBrowser, action: AlbumAction, album: CatalogueAlbum?, close: () -> Unit) {
    var name by remember(action, album) { mutableStateOf(if (action == AlbumAction.Rename) album?.name.orEmpty() else "") }
    val nameFocus = remember { FocusRequester() }
    val title = when (action) {
        AlbumAction.Create -> "Create album"
        AlbumAction.Rename -> "Rename album"
        AlbumAction.Delete -> "Delete album"
    }
    val deleting = action == AlbumAction.Delete
    val validName = name.isNotBlank() && name.codePointCount(0, name.length) <= 96 && name.none(Char::isISOControl)
    AlertDialog(
        onDismissRequest = { if (!browser.albumBusy) close() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (deleting) {
                    Text("Delete “${album?.name.orEmpty()}”? The photos will stay in the catalogue.")
                } else {
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().focusRequester(nameFocus),
                        label = { Text("Album name") },
                        singleLine = true, enabled = !browser.albumBusy)
                    LaunchedEffect(Unit) { nameFocus.requestFocus() }
                }
                browser.albumError?.let { Detail(it, error = true) }
            }
        },
        confirmButton = {
            Action(title, {
                when (action) {
                    AlbumAction.Create -> browser.createAlbum(name, close)
                    AlbumAction.Rename -> album?.let { browser.renameAlbum(it.id, name, close) }
                    AlbumAction.Delete -> album?.let { browser.deleteAlbum(it.id, close) }
                }
            }, enabled = !browser.albumBusy && (deleting || validName), primary = true)
        },
        dismissButton = { Action("Cancel", close, enabled = !browser.albumBusy) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

@Composable
internal fun AlbumSelectionMenu(browser: CatalogueBrowser, selection: List<Photo>, viewport: Container, busy: Boolean) {
    var open by remember { mutableStateOf(false) }
    val active = browser.activeAlbum
    if (browser.albums.isEmpty() || selection.none { it.catalogVersion != null }) return
    Box {
        Action("Album ▾", { open = true }, enabled = !browser.albumBusy && !busy, selected = open)
        EditorDropdown(open, { open = false }, viewport, Modifier) {
            if (active != null) {
                EditorDropdownItem("Remove from this album", selected = false) {
                    open = false
                    browser.changeMembership(active.id, selection, add = false)
                }
            }
            for (album in browser.albums) {
                if (album.id == active?.id) continue
                EditorDropdownItem("Add to ${album.name}", selected = false) {
                    open = false
                    browser.changeMembership(album.id, selection, add = true)
                }
            }
        }
    }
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

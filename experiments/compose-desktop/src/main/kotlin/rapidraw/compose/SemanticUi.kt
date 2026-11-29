package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun SemanticQueryField(search: SemanticBrowser, focus: FocusRequester, open: (Photo) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    val similar = search.similar?.let { "Similar to ${it.name}" }
    BasicTextField(
        value = search.query,
        onValueChange = search::type,
        modifier = modifier.focusRequester(focus).shortcutTextEntry().height(25.dp)
            .background(colors.surfaceVariant, shape).border(1.dp, colors.outlineVariant, shape)
            .semantics { contentDescription = similar ?: "Search photos by content" }
            .onPreviewKeyEvent { event ->
                val photo = search.selected
                if (photo == null || search.searching || event.type != KeyEventType.KeyDown || event.key != Key.Enter) {
                    false
                } else {
                    open(photo)
                    true
                }
            },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (search.query.isEmpty()) {
                    Text(similar ?: "Describe a photo…", color = if (similar == null) colors.onSurfaceVariant else colors.primary,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                field()
            }
        },
    )
}

@Composable
internal fun SemanticControls(state: EditorState, openSettings: () -> Unit) {
    val search = state.semantic
    val status = search.status
    val library = state.catalogue.scope
    val folder = state.folder?.takeIf { library == null && search.currentFolderOnly && state.catalogRoot != null }
    val scope = CatalogFilters(folder, state.minimumRating, state.flagFilter, state.colorFilter, state.captureFilter, library?.album)
    val finishedCount = if (search.indexing) null else status?.indexed
    LaunchedEffect(search.query, search.similar, scope, search.modelDirectory, search.runtimeReady,
        state.processing.mode, finishedCount, search.captureRevision, state.catalogue.revision) {
        search.request(scope)
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (search.modelDirectory == null || !search.runtimeReady) Action("Set up content search", openSettings)
            if (search.indexing) Action(if (search.pausingIndex) "Pausing…" else "Pause indexing", search::pause,
                enabled = !search.pausingIndex)
            else if ((status?.pending ?: 0) > 0) {
                Action("Index photos", { search.index() },
                    enabled = search.modelDirectory != null && search.runtimeReady && !search.preparing)
            }
            if ((status?.failed ?: 0) > 0 && !search.indexing) {
                Action("Retry failed", { search.index(retry = true) }, enabled = search.modelDirectory != null && search.runtimeReady)
            }
        }
        if (search.searching && search.photoResults.isNotEmpty()) Detail("Searching…")
        if (search.indexing || search.modelDirectory != null) search.setupError?.let { Detail(it, error = true) }
        status?.let {
            if (it.total == 0) Detail("Import a photo folder into the catalogue to start indexing.")
            else {
                val provider = search.actualProvider?.let { actual ->
                    listOfNotNull("Inference ${actual.active.label}", actual.device).joinToString(" · ")
                }
                Detail(listOfNotNull(
                    "${it.indexed} indexed · ${it.pending} pending · ${it.failed} failed · ${it.unavailable} unavailable",
                    provider,
                ).joinToString(" · "))
            }
            it.failure?.let { failure -> Detail(failure, error = true) }
        }
    }
}

@Composable
internal fun SemanticResults(state: EditorState, size: GalleryThumbnailSize, modifier: Modifier) {
    val search = state.semantic
    val status = search.status
    if (search.searchError != null || search.photoResults.isEmpty()) {
        val label = when {
            search.searchError != null -> checkNotNull(search.searchError)
            search.searching -> "Searching…"
            status == null || status.total == 0 -> "The catalogue has no photos to search."
            status.indexed == 0 -> "Index photos to search their content."
            search.query.isBlank() && search.similar == null -> "Describe a photo or choose Find similar."
            else -> "No indexed photos match the current filters."
        }
        Box(modifier.padding(8.dp)) {
            Detail(label, error = search.searchError != null)
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(size.width.dp),
        modifier = modifier,
        contentPadding = PaddingValues(bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(search.photoResults, key = { it.id }) { photo ->
            Thumbnail(
                state, photo, selected = search.selected?.id == photo.id, modifier = Modifier.height(size.height.dp),
                onOpen = { if (!search.searching) state.openCataloguePhoto(photo) },
                onSelect = { if (!search.searching) search.select(photo) },
            )
        }
    }
}

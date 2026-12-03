package rapidraw.compose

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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun SemanticControls(state: EditorState, openSettings: () -> Unit) {
    val search = state.semantic
    val status = search.status
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (search.modelDirectory == null || !search.runtimeReady) {
                Action("Set up content search", openSettings)
            }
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
        if (!search.visible) {
            val browser = state.catalogue
            if (browser.searchingContent && browser.photos.isNotEmpty()) Detail("Searching photo content…")
            browser.contentError?.let { Detail(it, error = true) }
        }
        if (search.indexing || search.modelDirectory != null) search.setupError?.let { Detail(it, error = true) }
        status?.let {
            if (it.total == 0) Detail("Import a photo folder into the catalogue to start indexing.")
            else {
                val activeProvider = if (search.visible) search.actualProvider else state.catalogue.contentProvider ?: search.actualProvider
                val provider = activeProvider?.let { actual ->
                    listOfNotNull("Inference ${actual.active.label}", actual.device, actual.precision?.label).joinToString(" · ")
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

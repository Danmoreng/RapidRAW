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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp

@Composable
internal fun SemanticQueryField(search: SemanticBrowser, focus: FocusRequester, open: (Photo) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    BasicTextField(
        value = search.query,
        onValueChange = search::type,
        modifier = Modifier.focusRequester(focus).widthIn(min = 250.dp, max = 360.dp).height(25.dp)
            .background(colors.surfaceVariant, shape).border(1.dp, colors.outlineVariant, shape)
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
                    Text("Describe a photo…", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                field()
            }
        },
    )
}

@Composable
internal fun SemanticControls(state: EditorState, chooseModel: () -> Unit) {
    val search = state.semantic
    val status = search.status
    var showSettings by remember { mutableStateOf(false) }
    val showSetup = search.modelDirectory == null || search.downloadProgress != null
    val library = state.catalogue.scope
    val folder = state.folder?.takeIf { library == null && search.currentFolderOnly && state.catalogRoot != null }
    val scope = CatalogFilters(folder, state.minimumRating, state.flagFilter, state.colorFilter, state.captureFilter, library?.album)
    val finishedCount = if (search.indexing) null else status?.indexed
    LaunchedEffect(search.query, search.similar, scope, search.modelDirectory, search.runtimeReady,
        search.requestedProvider, finishedCount, search.captureRevision, state.catalogue.revision) {
        search.request(scope)
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (library == null) {
                Action("Current folder", { search.limitToFolder(!search.currentFolderOnly) },
                    enabled = state.catalogRoot != null, selected = folder != null)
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
            if (!showSetup) Action("Model settings", { showSettings = !showSettings }, selected = showSettings)
        }
        if (showSetup || showSettings) {
            FlowRow(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background, RoundedCornerShape(6.dp)).padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val canChangeModel = !search.indexing && !search.preparing && !search.searching
                Action("Choose model folder…", chooseModel, enabled = canChangeModel)
                if (search.downloadProgress != null) {
                    Action(if (search.downloadPaused) "Pausing…" else "Pause download", search::pauseDownload,
                        enabled = !search.downloadPaused)
                } else if (search.modelDirectory == null) {
                    Action(if (search.downloadPaused) "Resume download" else "Download model · 1.8 GB",
                        search::download, enabled = !search.preparing)
                } else {
                    Action("Forget model folder", search::forget, enabled = canChangeModel)
                }
                if (search.runtimeReady) {
                    for (provider in search.providers) {
                        Action(provider.label, { search.chooseProvider(provider) }, selected = search.requestedProvider == provider,
                            enabled = canChangeModel, description = "${provider.label} inference")
                    }
                }
            }
        }
        search.similar?.let { Detail("Similar to ${it.name}") }
        if (search.searching && search.photoResults.isNotEmpty()) Detail("Searching…")
        when {
            search.downloadProgress != null -> {
                val progress = checkNotNull(search.downloadProgress)
                val label = if (progress.total > 0) {
                    "Downloading and verifying EmbeddingGemma 2 · ${progress.downloaded / 1_000_000} MB / ${progress.total / 1_000_000} MB"
                } else {
                    "Preparing EmbeddingGemma 2 download…"
                }
                Detail(label)
            }
            search.preparing -> Detail("Verifying EmbeddingGemma 2…")
            search.setupError != null -> Detail(checkNotNull(search.setupError), error = true)
            !search.runtimeReady -> Detail("The ONNX Runtime library is unavailable.")
            search.modelDirectory == null -> Detail("Choose the verified EmbeddingGemma 2 files to search photos by content.")
        }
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
        search.actualProvider?.fallback?.let { Detail("CPU fallback · $it") }
    }
}

@Composable
internal fun SemanticResults(state: EditorState, modifier: Modifier) {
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
        columns = GridCells.Adaptive(170.dp),
        modifier = modifier,
        contentPadding = PaddingValues(bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(search.photoResults, key = { it.id }) { photo ->
            Thumbnail(
                state, photo, selected = search.selected?.id == photo.id, modifier = Modifier.height(130.dp),
                onOpen = { if (!search.searching) state.openCataloguePhoto(photo) },
                onSelect = { if (!search.searching) search.select(photo) },
            )
        }
    }
}

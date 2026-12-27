package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import java.awt.Container

private enum class SettingsPage(val title: String) {
    General("General"), CatalogueData("Catalogue and data"), Shortcuts("Shortcuts"),
}

@Composable
internal fun SettingsScreen(
    state: EditorState, workspace: WorkspaceUi, viewport: Container, adapterName: String?, modifier: Modifier,
    chooseModel: () -> Unit, chooseCatalogueDirectory: (String) -> Unit,
    relinkCatalog: (CatalogRoot) -> Unit, backupCatalog: () -> Unit, restoreCatalog: () -> Unit, close: () -> Unit,
) {
    var cameraDefaults by remember { mutableStateOf(false) }
    val maskRequest = remember { state.takeMaskSettingsRequest() }
    var jumpToMasks by remember { mutableStateOf(maskRequest) }
    var page by remember { mutableStateOf(if (maskRequest) SettingsPage.CatalogueData else SettingsPage.General) }
    val masks = remember { BringIntoViewRequester() }
    val scroll = rememberScrollState()
    Column(modifier.fillMaxSize().verticalScroll(scroll).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditorIconButton(EditorIcon.Gallery, "Back from settings", close)
            PanelTitle("Settings")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            for (item in SettingsPage.entries) Action(item.title, { page = item }, selected = item == page)
        }
        Column(Modifier.widthIn(max = 750.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (page == SettingsPage.General) {
                Island(Modifier.fillMaxWidth()) {
                    PanelTitle("Processing")
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        for (mode in ProcessingMode.entries) {
                            Action(mode.label, { state.selectProcessingMode(mode) }, selected = state.processing.mode == mode,
                                enabled = !state.savingProcessingMode && !state.semantic.indexing && !state.semantic.preparing)
                        }
                    }
                    Detail("Applies to RAW development, BM3D, content search, series review and automatic masks.")
                    Detail("GPU processing falls back to the CPU when needed.")
                    Detail(adapterName?.let { "Preview device: $it" } ?: "Preview device unavailable")
                }
                Island(Modifier.fillMaxWidth()) {
                    PanelTitle("RAW preview cache")
                    val budget = state.processing.rawCache
                    val full = state.fullRawUsage
                    val small = state.smallRawUsage
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        for (size in RawCacheSize.entries) {
                            Action(size.label, { state.selectProcessingMode(cache = size) },
                                selected = budget == size, enabled = !state.savingProcessingMode)
                        }
                    }
                    Detail("RAM used by RAW previews · ${(full.bytes + small.bytes) / 1048576} / ${budget.mebibytes} MiB")
                    Detail("Full resolution · ${full.count} frames · ${full.mebibytes} / ${budget.mebibytes * 3 / 4} MiB")
                    Detail("Quick previews · ${small.count} frames · ${small.mebibytes} / ${budget.mebibytes / 4} MiB")
                    Detail("Active processing, denoising and GPU memory use separate resources.")
                }
                Island(Modifier.fillMaxWidth()) {
                    PanelTitle("RAW development")
                    if (cameraDefaults) CameraDefaultsPanel(state, viewport) { cameraDefaults = false }
                    else Action("Camera defaults…", { cameraDefaults = true })
                    CompactCheckOption("One open adjustment group per tab", workspace.layout.soloAdjustmentGroups,
                        { value -> workspace.update { copy(soloAdjustmentGroups = value) } })
                }
                Island(Modifier.fillMaxWidth()) {
                    PanelTitle("Filmstrip and thumbnails")
                    CompactCheckOption("Show edited badges", workspace.layout.showEditedBadges,
                        { value -> workspace.update { copy(showEditedBadges = value) } })
                    CompactCheckOption("Always show filenames in the filmstrip", workspace.layout.showFilmstripNames,
                        { value -> workspace.update { copy(showFilmstripNames = value) } })
                    CompactCheckOption("Advance after rating in the editor", workspace.layout.advanceAfterRating,
                        { value -> workspace.update { copy(advanceAfterRating = value) } })
                }
            } else if (page == SettingsPage.CatalogueData) {
                CatalogueDataSettings(state, chooseCatalogueDirectory, relinkCatalog, backupCatalog, restoreCatalog)
                Island(Modifier.fillMaxWidth().bringIntoViewRequester(masks)) {
                    PanelTitle("Local photo models")
                    PhotoModelSettings(state)
                }
                Island(Modifier.fillMaxWidth()) {
                    PanelTitle("Content search")
                    EmbeddingModelSettings(state.semantic, chooseModel)
                }
            } else {
                ShortcutSettings()
            }
        }
    }
    LaunchedEffect(page) {
        if (page == SettingsPage.CatalogueData && jumpToMasks) {
            jumpToMasks = false
            masks.bringIntoView()
        } else scroll.scrollTo(0)
    }
}

@Composable
private fun CatalogueDataSettings(
    state: EditorState, chooseDirectory: (String) -> Unit, relink: (CatalogRoot) -> Unit,
    backup: () -> Unit, restore: () -> Unit,
) {
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<NamedCatalogue?>(null) }
    val idle = state.catalogTask == null
    Island(Modifier.fillMaxWidth()) {
        PanelTitle("Catalogues")
        Action("New catalogue…", {
            creating = true
            renaming = null
        }, enabled = idle && !creating)
        if (creating) CatalogueNameFields(null, close = { creating = false }, save = chooseDirectory)
        for (entry in state.namedCatalogues) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f)) {
                    val label = when (entry.directory) {
                        state.nextCatalogue -> " · opens on restart"
                        state.activeCatalogueDirectory -> " · active"
                        else -> ""
                    }
                    Detail(entry.name + label)
                    Detail(entry.directory.toString())
                }
                Action("Rename…", {
                    renaming = entry
                    creating = false
                }, enabled = idle && renaming != entry, description = "Rename ${entry.name}")
                if (entry.directory != (state.nextCatalogue ?: state.activeCatalogueDirectory)) {
                    Action("Open on restart", { state.selectNamedCatalogue(entry) }, enabled = idle)
                }
            }
            if (renaming == entry) {
                CatalogueNameFields(entry, close = { renaming = null }) { name -> state.renameNamedCatalogue(entry, name) }
            }
        }
        CatalogPanel(state, relink, backup, restore)
    }
    Island(Modifier.fillMaxWidth()) {
        PanelTitle("Storage locations")
        state.activeCatalogueDirectory?.let { directory ->
            Detail("Catalogue database and LUTs")
            Detail(directory.toString())
            Action("Show catalogue folder", { state.revealInFileManager(directory) })
        }
        Detail("RAW, BM3D and thumbnail caches")
        Detail(composeCacheDirectory.toString())
        Action("Show cache folder", { state.revealInFileManager(composeCacheDirectory) })
    }
}

@Composable
private fun CatalogueNameFields(entry: NamedCatalogue?, close: () -> Unit, save: (String) -> Unit) {
    var name by remember(entry) { mutableStateOf(entry?.name.orEmpty()) }
    val focus = remember { FocusRequester() }
    val valid = NamedCatalogues.validName(name.trim()) && name.trim() != entry?.name
    val submit = {
        close()
        save(name)
    }
    CompactTextField(name, { name = it }, "Catalogue name", Modifier.widthIn(max = 320.dp).focusRequester(focus).onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when {
            it.key == Key.Escape -> close()
            it.key == Key.Enter && valid -> submit()
            else -> return@onPreviewKeyEvent false
        }
        true
    })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Action(if (entry == null) "Choose location…" else "Rename", submit, enabled = valid, primary = true)
        Action("Cancel", close)
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
private fun PhotoModelSettings(state: EditorState) {
    if (!state.photoModelRuntimeReady) {
        Detail("Local photo models need ONNX Runtime.")
        return
    }
    for (model in PhotoModel.entries) {
        val progress = state.photoModelProgress.takeIf { state.photoModelDownloading == model }
        when {
            progress != null -> {
                val message = if (progress.total == 0L) "Preparing ${model.label} download…"
                    else "${model.label} · ${progress.downloaded / 1_000_000} / ${progress.total / 1_000_000} MB"
                Detail(message)
                Action("Pause download", state::pausePhotoModelDownload)
            }
            state.photoModelReady(model) -> Detail("${model.label} is available.")
            else -> Action("Download ${model.label} · ${state.photoModelMegabytes(model)} MB",
                { state.downloadPhotoModel(model) }, enabled = state.photoModelDownloading == null)
        }
        state.photoModelError(model)?.let { Detail(it, error = true) }
    }
    state.automaticMaskStatus?.let { Detail(it) }
}

@Composable
private fun EmbeddingModelSettings(search: SemanticBrowser, chooseModel: () -> Unit) {
    val progress = search.downloadProgress
    val canChangeModel = !search.indexing && !search.preparing && !search.searching && progress == null
    Detail("EmbeddingGemma 2")
    Detail(search.modelDirectory?.toString() ?: "Choose an existing model folder or download the model.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Action("Choose model folder…", chooseModel, enabled = canChangeModel)
        if (progress != null) {
            Action(if (search.downloadPaused) "Pausing…" else "Pause download", search::pauseDownload, enabled = !search.downloadPaused)
        } else {
            search.modelToDownload?.let { precision ->
                val label = if (search.downloadPaused) "Resume download" else
                    "Download ${precision.label} · ${precision.downloadSize}"
                Action(label, search::download, enabled = canChangeModel)
            }
            if (search.modelDirectory != null) Action("Forget model folder", search::forget, enabled = canChangeModel)
        }
    }
    if (search.runtimeReady) {
        search.actualProvider?.let { Detail(listOfNotNull(it.active.label, it.device, it.precision?.label).joinToString(" · ")) }
        search.actualProvider?.fallback?.let { Detail("Fallback · $it") }
    } else Detail("The ONNX Runtime library is unavailable.")
    if (progress != null) {
        Detail(if (progress.total == 0L) "Preparing model download…" else
            "Downloading and verifying · ${progress.downloaded / 1_000_000} MB / ${progress.total / 1_000_000} MB")
    } else if (search.preparing) Detail("Verifying EmbeddingGemma 2…")
    search.setupError?.let { Detail(it, error = true) }
}

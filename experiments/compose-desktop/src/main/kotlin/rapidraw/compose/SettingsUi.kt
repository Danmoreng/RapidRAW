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
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
                                enabled = !state.savingProcessingMode)
                        }
                    }
                    Detail("Applies to BM3D, content search and automatic masks. GPU failures fall back to CPU.")
                    Detail(adapterName?.let { "Preview device: $it" } ?: "Preview device unavailable")
                }
                Island(Modifier.fillMaxWidth()) {
                    PanelTitle("RAW development")
                    Action("Camera defaults…", { cameraDefaults = true })
                    Action("One open adjustment group per tab",
                        { workspace.update { copy(soloAdjustmentGroups = !soloAdjustmentGroups) } },
                        selected = workspace.layout.soloAdjustmentGroups)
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
                    PanelTitle("Automatic mask models")
                    MaskModelSettings(state)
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
    if (cameraDefaults) CameraDefaultsDialog(state, viewport, close = { cameraDefaults = false })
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
        Action("New catalogue…", { creating = true }, enabled = idle)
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
                Action("Rename…", { renaming = entry }, enabled = idle, description = "Rename ${entry.name}")
                if (entry.directory != (state.nextCatalogue ?: state.activeCatalogueDirectory)) {
                    Action("Open on restart", { state.selectNamedCatalogue(entry) }, enabled = idle)
                }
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
    val entry = renaming
    if (creating || entry != null) {
        var name by remember(entry) { mutableStateOf(entry?.name.orEmpty()) }
        val close = {
            creating = false
            renaming = null
        }
        AlertDialog(onDismissRequest = close,
            title = { PanelTitle(if (entry == null) "New catalogue" else "Rename catalogue") },
            text = {
                CompactTextField(name, { name = it }, "Catalogue name")
            },
            confirmButton = {
                Action(if (entry == null) "Choose location…" else "Rename", {
                    close()
                    if (entry == null) chooseDirectory(name) else state.renameNamedCatalogue(entry, name)
                }, enabled = NamedCatalogues.validName(name.trim()) && name.trim() != entry?.name, primary = true)
            },
            dismissButton = { Action("Cancel", close) },
        )
    }
}

@Composable
private fun MaskModelSettings(state: EditorState) {
    val progress = state.maskDownloadProgress
    when {
        !state.maskRuntimeReady -> Detail("Automatic masks need ONNX Runtime.")
        progress != null -> {
            val message = if (progress.total == 0L) "Preparing model download…"
                else "Downloading models · ${progress.downloaded / 1_000_000} / ${progress.total / 1_000_000} MB"
            Detail(message)
            Action("Pause download", state::pauseMaskDownload)
        }
        state.maskModels != null -> Detail("Automatic mask models are available.")
        else -> Action("Download models · ${state.maskModelMegabytes} MB", state::downloadMaskModels)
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
        } else if (search.modelDirectory == null) {
            Action(if (search.downloadPaused) "Resume download" else "Download model · 1.8 GB", search::download, enabled = canChangeModel)
        } else {
            Action("Forget model folder", search::forget, enabled = canChangeModel)
        }
    }
    if (search.runtimeReady) {
        search.actualProvider?.let { Detail(listOfNotNull(it.active.label, it.device).joinToString(" · ")) }
        search.actualProvider?.fallback?.let { Detail("CPU fallback · $it") }
    } else Detail("The ONNX Runtime library is unavailable.")
    if (progress != null) {
        Detail(if (progress.total == 0L) "Preparing model download…" else
            "Downloading and verifying · ${progress.downloaded / 1_000_000} MB / ${progress.total / 1_000_000} MB")
    } else if (search.preparing) Detail("Verifying EmbeddingGemma 2…")
    search.setupError?.let { Detail(it, error = true) }
}

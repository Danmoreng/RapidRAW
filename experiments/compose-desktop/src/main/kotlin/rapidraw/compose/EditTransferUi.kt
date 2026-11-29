package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.awt.Container
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class EditDialog(val label: String) {
    Copy("Copy edits"), Paste("Paste edits"), SavePreset("Save preset"), ApplyPreset("Apply preset"),
}

@Composable
internal fun EditMenu(
    state: EditorState, photoViewport: Container, iconButton: Boolean = false,
    openRequest: Int = 0, showTrigger: Boolean = true, presetsOnly: Boolean = false,
) {
    var open by remember { mutableStateOf(false) }
    val currentPhoto = state.selected?.id
    var browsePresets by remember(currentPhoto) { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<EditDialog?>(null) }
    var removeCopy by remember { mutableStateOf<PhotoId?>(null) }
    var cameraDefaults by remember { mutableStateOf(false) }
    val enabled = state.canCopyEdits || state.canApplyEdits || state.canSaveAll || state.canCreateCopy
    LaunchedEffect(openRequest) { if (openRequest > 0) open = true }
    Box {
        val toggleMenu = {
            if (browsePresets) browsePresets = false else open = !open
        }
        if (presetsOnly) {
            EditorIconButton(EditorIcon.Presets, "Presets", { browsePresets = !browsePresets },
                enabled = state.canPreviewPreset, selected = browsePresets)
        } else if (showTrigger && iconButton) {
            EditorIconButton(EditorIcon.Edits, "Edit transfer and presets", toggleMenu,
                enabled = enabled, selected = open || browsePresets)
        } else if (showTrigger) {
            Action("Edits ▾", toggleMenu, enabled = enabled, description = "Edit transfer and presets")
        }
        EditorDropdown(open, { open = false }, photoViewport, Modifier) {
            for (item in EditDialog.entries) {
                val canOpen = when (item) {
                    EditDialog.Copy, EditDialog.SavePreset -> state.canCopyEdits
                    EditDialog.Paste -> state.canApplyEdits && state.copiedEdits != null
                    EditDialog.ApplyPreset -> state.canApplyEdits
                }
                EditorDropdownItem("${item.label}…", selected = false, enabled = canOpen) {
                    open = false
                    if (item == EditDialog.ApplyPreset && state.canPreviewPreset) {
                        browsePresets = true
                    } else {
                        dialog = item
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            EditorDropdownItem("Camera defaults…", selected = false) {
                open = false
                cameraDefaults = true
            }
            EditorDropdownItem("Save all edits", selected = false, enabled = state.canSaveAll) {
                open = false
                state.saveAll()
            }
            EditorDropdownItem("Create virtual copy", selected = false, enabled = state.canCreateCopy) {
                open = false
                state.createVirtualCopy()
            }
            val current = state.selected?.id
            if (current != null && current.copy > 0) {
                EditorDropdownItem("Remove virtual copy…", selected = false, enabled = state.canRemoveCopy) {
                    open = false
                    removeCopy = current
                }
            }
        }
        if (browsePresets && currentPhoto != null && state.canPreviewPreset) {
            PresetBrowser(state, currentPhoto, photoViewport, { browsePresets = false }) {
                browsePresets = false
                dialog = EditDialog.ApplyPreset
            }
        }
    }
    dialog?.let { mode ->
        TransferDialog(state, mode, close = { dialog = null })
    }
    if (cameraDefaults) CameraDefaultsDialog(state, photoViewport, close = { cameraDefaults = false })
    removeCopy?.let { copy ->
        AlertDialog(
            onDismissRequest = { removeCopy = null },
            title = { Text("Remove virtual copy?") },
            text = { Text("This removes the saved edits for ${copy.name}.") },
            dismissButton = { Action("Cancel", { removeCopy = null }) },
            confirmButton = {
                Action("Remove copy", {
                    removeCopy = null
                    state.removeVirtualCopy(copy)
                })
            },
        )
    }
}

@Composable
private fun PresetBrowser(
    state: EditorState,
    photo: PhotoId,
    photoViewport: Container,
    dismiss: () -> Unit,
    chooseGroups: () -> Unit,
) {
    var presets by remember { mutableStateOf<List<Pair<String, Result<EditSelection>>>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var highlighted by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        runCatching {
            withContext(Dispatchers.IO) {
                Presets.names().map { name -> name to runCatching { Presets.load(name) } }
            }
        }.onSuccess { presets = it }
            .onFailure { error = it.message ?: "Could not list presets." }
    }
    DisposableEffect(state, photo) {
        onDispose { state.previewPreset(photo, null) }
    }
    EditorDropdown(true, dismiss, photoViewport, Modifier) {
        val entries = presets
        val status = error ?: when {
            entries == null -> "Loading presets…"
            entries.isEmpty() -> "No saved presets."
            else -> null
        }
        if (status != null) EditorDropdownItem(status, selected = false, enabled = false) {}
        for ((name, loaded) in entries.orEmpty()) {
            val selection = loaded.getOrNull()
            EditorDropdownItem(name, selected = false, onHighlight = { active ->
                if (active && selection != null) {
                    highlighted = name
                    state.previewPreset(photo, selection)
                } else if (highlighted == name) {
                    highlighted = null
                    state.previewPreset(photo, null)
                }
            }) {
                loaded.onSuccess {
                    state.applyPreset(photo, name, it)
                    dismiss()
                }.onFailure { state.showNotice(it.message ?: "Could not load preset $name.") }
            }
        }
        if (!entries.isNullOrEmpty()) {
            EditorDropdownItem("Choose adjustment groups…", selected = false, onHighlight = { active ->
                if (active) {
                    highlighted = null
                    state.previewPreset(photo, null)
                }
            }, onClick = chooseGroups)
        }
    }
}

@Composable
internal fun TransferDialog(
    state: EditorState, mode: EditDialog, sourcePhoto: Photo? = null, targetPhotos: List<Photo>? = null,
    close: () -> Unit,
) {
    val saving = mode == EditDialog.SavePreset
    val choosing = mode == EditDialog.ApplyPreset
    val applying = mode == EditDialog.Paste || choosing
    var selection by remember(mode) {
        mutableStateOf(when (mode) {
            EditDialog.Paste -> state.copiedEdits
            EditDialog.ApplyPreset -> null
            else -> if (sourcePhoto == null) EditSelection(state.edit, AdjustmentGroup.standard) else null
        })
    }
    var groups by remember(selection) { mutableStateOf(selection?.groups.orEmpty()) }
    var name by remember(mode) { mutableStateOf("") }
    var marked by remember(mode) { mutableStateOf(state.selected == null) }
    var presetNames by remember(mode) { mutableStateOf<List<String>?>(null) }
    var problem by remember(mode) { mutableStateOf<String?>(null) }
    var busy by remember(mode) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(sourcePhoto) {
        if (sourcePhoto != null) {
            try {
                selection = EditSelection(state.photoEditForTransfer(sourcePhoto), AdjustmentGroup.standard)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                problem = failure.message ?: "Could not read edits."
            }
        }
    }

    LaunchedEffect(mode) {
        if (choosing) {
            withContext(Dispatchers.IO) { runCatching { Presets.names() } }
                .onSuccess { presetNames = it }
                .onFailure { problem = it.message ?: "Could not list presets." }
        }
    }
    LaunchedEffect(mode, name) {
        if (choosing && name.isNotEmpty()) {
            withContext(Dispatchers.IO) { runCatching { Presets.load(name) } }
                .onSuccess { selection = it }
                .onFailure { problem = it.message ?: "Could not load preset." }
        }
    }

    val dismiss = { if (!busy) close() }
    val eligibleTarget = if (targetPhotos != null) state.canModifyPhotos(targetPhotos)
        else if (marked) state.marked.isNotEmpty() else state.selected != null
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(mode.label, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (saving) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; problem = null },
                        label = { Text("Preset name") },
                        modifier = Modifier.fillMaxWidth().shortcutTextEntry(),
                        singleLine = true,
                        enabled = !busy,
                        isError = name.isNotBlank() && !Presets.validName(name),
                    )
                }
                if (choosing) {
                    val names = presetNames
                    if (names != null && names.isEmpty()) Text("No saved presets.")
                    if (names == null && problem == null) Text("Loading presets…")
                    if (!names.isNullOrEmpty()) {
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = 132.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            for (preset in names) {
                                Action(preset, {
                                    if (name != preset) {
                                        selection = null
                                        problem = null
                                        name = preset
                                    }
                                }, selected = name == preset)
                            }
                        }
                    }
                }
                val source = selection
                if (source != null) {
                    val available = if (applying) source.groups else AdjustmentGroup.entries.toSet()
                    Column {
                        for (group in AdjustmentGroup.entries.filter { it in available }) {
                            val checked = group in groups
                            Row(
                                Modifier.fillMaxWidth().toggleable(
                                    value = checked, enabled = !busy, role = Role.Checkbox,
                                    onValueChange = { groups = if (it) groups + group else groups - group },
                                ).padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(checked, onCheckedChange = null, modifier = Modifier.size(20.dp))
                                Text(group.label, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                if (applying && targetPhotos == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Action("Current photo", { marked = false }, enabled = state.selected != null, selected = !marked)
                        Action("Marked (${state.marked.size})", { marked = true },
                            enabled = state.marked.isNotEmpty(), selected = marked)
                    }
                }
                if (targetPhotos != null) Detail(targetPhotos.singleOrNull()?.name ?: "${targetPhotos.size} photos")
                if (sourcePhoto != null) Detail(if (selection == null && problem == null) "Loading edits…" else sourcePhoto.name)
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            val verb = when {
                saving -> if (busy) "Saving…" else "Save preset"
                applying -> "Apply"
                else -> "Copy"
            }
            val valid = selection != null && groups.isNotEmpty() && !busy &&
                (!saving || Presets.validName(name)) && (!applying || eligibleTarget)
            Action(verb, {
                val transfer = selection?.copy(groups = groups)
                if (transfer != null) {
                    when {
                        saving -> {
                            val snapshotName = name
                            busy = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { runCatching { Presets.save(snapshotName, transfer) } }
                                busy = false
                                result.onSuccess { close() }.onFailure { problem = it.message ?: "Could not save preset." }
                            }
                        }
                        applying -> {
                            if (targetPhotos == null) state.applyEdits(transfer, marked)
                            else state.applyEdits(transfer, targetPhotos)
                            close()
                        }
                        else -> {
                            state.copyEdits(transfer)
                            close()
                        }
                    }
                }
            }, enabled = valid, primary = true)
        },
        dismissButton = { Action("Cancel", dismiss, enabled = !busy) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

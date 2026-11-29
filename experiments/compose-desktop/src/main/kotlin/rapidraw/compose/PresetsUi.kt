package rapidraw.compose

import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import kotlin.io.path.name
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PresetConfirmation { Update, Remove }
private enum class RecipeFileAction { Import, Export }

@Composable
internal fun PresetsPanel(state: EditorState) {
    val photo = state.selected?.id
    var presets by remember { mutableStateOf<Map<String, Result<EditSelection>>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var hovered by remember(photo) { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf(true) }
    var toMarked by remember(photo) { mutableStateOf(false) }
    var newPreset by remember(photo) { mutableStateOf(false) }
    var confirmation by remember(photo) { mutableStateOf<PresetConfirmation?>(null) }
    var fileAction by remember(photo) { mutableStateOf<RecipeFileAction?>(null) }
    var filePath by remember(photo) { mutableStateOf("") }
    var name by remember(photo) { mutableStateOf("") }
    var newGroups by remember(photo) { mutableStateOf(AdjustmentGroup.standard) }
    val allTools = remember { AdjustmentTool.entries.toSet() }
    var newTools by remember(photo) { mutableStateOf(allTools) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { readPresets() } }
            .onSuccess { presets = it }.onFailure { problem = it.message ?: "Could not list presets." }
    }

    fun changePresets(select: String?, message: String, operation: () -> Unit) {
        working = true
        problem = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { operation(); readPresets() } }
            working = false
            result.onSuccess {
                presets = it
                selected = select?.takeIf(it::containsKey)
                hovered = null
                confirmation = null
                fileAction = null
                newPreset = false
                state.showNotice(message)
            }.onFailure { problem = it.message ?: "Could not change the presets." }
        }
    }

    val target = selected
    val loaded = target?.let { presets?.get(it) }
    val selection = loaded?.getOrNull()
    var previewPausedAfterApply by remember(target, photo, selection) { mutableStateOf(false) }
    var groups by remember(target, selection) { mutableStateOf(selection?.groups.orEmpty()) }
    val availableTools = selection?.selectedTools.orEmpty()
    var tools by remember(target, selection) { mutableStateOf(availableTools) }
    var amount by remember(target, photo) { mutableStateOf(100f) }
    val transfer = selection?.copy(groups = groups, tools = tools, amount = amount / 100f)
        ?.takeIf { it.selectedTools.isNotEmpty() }
    val appliesSettings = amount > 0f && transfer?.selectedTools?.any { it.blends || amount == 100f } == true
    val ready = state.canPreviewPreset && !working && !newPreset && confirmation == null && fileAction == null
    val shown = if (!ready || !preview) null else when (val highlight = hovered) {
        null, target -> transfer.takeUnless { previewPausedAfterApply }
        else -> presets?.get(highlight)?.getOrNull()
    }
    DisposableEffect(state, photo) {
        onDispose { if (photo != null) state.previewPreset(photo, null) }
    }
    LaunchedEffect(state, photo, shown) {
        if (photo != null) state.previewPreset(photo, shown)
    }

    val list = presets
    if (list == null && problem == null) Detail("Loading presets…")
    if (list?.isEmpty() == true && !newPreset) Detail("No saved presets.")
    if (!newPreset && fileAction == null && !list.isNullOrEmpty()) {
        Column(Modifier.fillMaxWidth().heightIn(max = 152.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (preset in list.keys) {
                key(preset) {
                    PresetRow(preset, target == preset, enabled = !working && confirmation == null,
                        onHover = { active ->
                            if (active) hovered = preset
                            else if (hovered == preset) hovered = null
                        },
                        onSelect = {
                            previewPausedAfterApply = false
                            selected = preset
                            problem = null
                        })
                }
            }
        }
    }

    val pending = confirmation
    when {
        newPreset -> {
            val cancel = {
                newPreset = false
                problem = null
            }
            CompactTextField(name, { name = it; problem = null }, "Preset name",
                modifier = Modifier.fillMaxWidth().onPreviewKeyEvent {
                    if (!working && it.type == KeyEventType.KeyDown && it.key == Key.Escape) {
                        cancel()
                        true
                    } else false
                },
                enabled = !working, isError = name.isNotBlank() && !Presets.validName(name))
            AdjustmentGroupChoices(AdjustmentGroup.entries.toSet(), newGroups, { newGroups = it }, !working)
            AdjustmentToolChoices(newGroups, allTools, newTools, { newTools = it }, !working)
            val snapshot = EditSelection(state.edit, newGroups, newTools)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Action(if (working) "Saving…" else "Save preset", {
                    val fileName = name.trim()
                    changePresets(fileName, "Preset saved.") { Presets.save(fileName, snapshot) }
                }, enabled = !working && state.canCopyEdits && snapshot.selectedTools.isNotEmpty() && Presets.validName(name), primary = true)
                Action("Cancel", cancel, enabled = !working)
            }
        }
        fileAction != null -> {
            val importing = fileAction == RecipeFileAction.Import
            Detail(if (importing) "File to import (.rrpreset.json)" else "Save recipe as (.rrpreset.json)")
            val path = remember(filePath) {
                runCatching { Path.of(filePath.trim()) }.getOrNull()?.takeIf { it.isAbsolute && it.fileName != null }
            }
            val valid = path?.name?.endsWith(Presets.SUFFIX, ignoreCase = true) == true
            CompactTextField(filePath, { filePath = it; problem = null }, "Recipe file path",
                placeholder = "Absolute file path", enabled = !working, isError = filePath.isNotBlank() && !valid)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Action(if (importing) "Import recipe" else "Export recipe", {
                    if (path != null && valid) {
                        if (importing) {
                            val incoming = path.name.dropLast(Presets.SUFFIX.length)
                            changePresets(incoming, "Recipe imported.") { Presets.importFile(path) }
                        } else if (target != null) {
                            changePresets(target, "Recipe exported.") { Presets.exportFile(target, path) }
                        }
                    }
                }, enabled = !working && valid, primary = true)
                Action("Cancel", { fileAction = null; problem = null }, enabled = !working)
            }
        }
        target != null && pending != null -> {
            Detail(if (pending == PresetConfirmation.Update) "Update “$target” from the current photo?"
                else "Remove “$target” from the preset library?")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (pending == PresetConfirmation.Update) {
                    Action("Update preset", {
                        val edit = state.edit
                        changePresets(target, "Preset updated.") { Presets.update(target, edit) }
                    }, enabled = !working && state.canCopyEdits, primary = true)
                } else {
                    Action("Remove preset", {
                        changePresets(null, "Preset removed.") { Presets.remove(target) }
                    }, enabled = !working, primary = true)
                }
                Action("Cancel", { confirmation = null; problem = null }, enabled = !working)
            }
        }
        target != null -> {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            loaded?.exceptionOrNull()?.let { Detail(it.message ?: "Could not load preset.", error = true) }
            if (selection != null) {
                AdjustmentGroupChoices(selection.groups, groups, {
                    groups = it
                    previewPausedAfterApply = false
                }, ready)
                AdjustmentToolChoices(groups, availableTools, tools, {
                    tools = it
                    previewPausedAfterApply = false
                }, ready)
                EditSlider("Preset amount", amount, 0f..100f, SliderFormat.Percent, {}, defaultValue = 100f) {
                    amount = it
                    previewPausedAfterApply = false
                }
                if (amount in 0f..<100f && transfer?.selectedTools?.any { !it.blends } == true) {
                    Detail("Curves, profiles and other discrete settings apply at 100%.")
                }
                CompactCheckOption("Preview", preview, {
                    preview = it
                    previewPausedAfterApply = false
                }, enabled = ready)
                val marked = toMarked && state.marked.isNotEmpty()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Action("Current photo", { toMarked = false }, enabled = ready, selected = !marked)
                    Action("Marked (${state.marked.size})", { toMarked = true },
                        enabled = ready && state.marked.isNotEmpty(), selected = marked)
                }
                Action("Apply preset", {
                    if (photo != null && transfer != null) {
                        // The committed edit becomes the new blend target after Apply.
                        previewPausedAfterApply = true
                        hovered = null
                        if (marked) {
                            state.previewPreset(photo, null)
                            state.applyEdits(transfer, toMarked = true, historyLabel = "Preset · $target")
                        } else state.applyPreset(photo, target, transfer)
                    }
                }, enabled = ready && appliesSettings, primary = true)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Action("Update from current…", { confirmation = PresetConfirmation.Update },
                    enabled = ready && selection != null)
                Action("Remove…", { confirmation = PresetConfirmation.Remove }, enabled = !working)
                Action("Export recipe…", {
                    filePath = state.folder?.resolve("$target${Presets.SUFFIX}")?.toString().orEmpty()
                    fileAction = RecipeFileAction.Export
                    problem = null
                }, enabled = !working && selection != null)
            }
        }
    }
    if (!newPreset && pending == null && fileAction == null) {
        if (target != null) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Action("New preset…", {
                name = ""
                newGroups = AdjustmentGroup.standard
                newTools = allTools
                problem = null
                hovered = null
                newPreset = true
            }, enabled = state.canCopyEdits && !working)
            Action("Import recipe…", {
                filePath = ""
                fileAction = RecipeFileAction.Import
                problem = null
            }, enabled = !working)
        }
    }
    problem?.let { Detail(it, error = true) }
}

private fun readPresets(): Map<String, Result<EditSelection>> =
    Presets.names().associateWith { name -> runCatching { Presets.load(name) } }

@Composable
private fun PresetRow(name: String, selected: Boolean, enabled: Boolean, onHover: (Boolean) -> Unit, onSelect: () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val highlighted = enabled && (hovered || focused)
    LaunchedEffect(highlighted) { onHover(highlighted) }
    Box(Modifier.fillMaxWidth().hoverable(interactions, enabled = enabled)) {
        Action(name, onSelect, selected = selected, enabled = enabled,
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused })
    }
}

package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PresetChange { Update, Remove }

@Composable
internal fun PresetManagement(state: EditorState, close: () -> Unit) {
    var presets by remember { mutableStateOf<List<String>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var change by remember { mutableStateOf<PresetChange?>(null) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val dismiss = { if (!working) close() }
    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { Presets.names() } }.onSuccess { presets = it }
            .onFailure { problem = it.message ?: "Could not read presets." }
    }
    val target = selected
    val pending = change
    AlertDialog(onDismissRequest = { if (pending == null) dismiss() else if (!working) change = null },
        title = { PanelTitle("Manage presets") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (presets == null && problem == null) Detail("Loading presets…")
                if (presets?.isEmpty() == true) Detail("No saved presets.")
                Column(Modifier.fillMaxWidth().heightIn(max = 214.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (name in presets.orEmpty()) {
                        Action(name, { selected = name }, enabled = !working && pending == null, selected = name == target)
                    }
                }
                if (pending == null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Action("Update from current photo…", { change = PresetChange.Update }, enabled = target != null &&
                            state.canCopyEdits && !working)
                        Action("Remove preset…", { change = PresetChange.Remove }, enabled = target != null && !working)
                    }
                } else {
                    Detail(if (pending == PresetChange.Update) "Update “$target” with the current photo’s adjustments?"
                        else "Remove “$target” from the preset library?")
                }
                problem?.let { Detail(it, error = true) }
            }
        },
        confirmButton = {
            if (pending == null || target == null) Action("Close", dismiss, enabled = !working)
            else Action(if (pending == PresetChange.Update) "Update" else "Remove", {
                val edit = state.edit
                problem = null
                working = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            if (pending == PresetChange.Update) Presets.update(target, edit) else Presets.remove(target)
                            Presets.names()
                        }
                    }
                    working = false
                    result.onSuccess {
                        presets = it
                        if (target !in it) selected = null
                        change = null
                        state.showNotice(if (pending == PresetChange.Update) "Preset updated." else "Preset removed.")
                    }.onFailure { problem = it.message ?: "Could not change the preset." }
                }
            }, enabled = !working, primary = true)
        },
        dismissButton = if (pending != null) ({ Action("Cancel", { change = null }, enabled = !working) }) else null,
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DefaultPresetChoice(val preset: String? = null, val inherits: Boolean = false)

@Composable
internal fun CameraDefaultsDialog(state: EditorState, photoViewport: Container, close: () -> Unit) {
    val original = remember { state.cameraDefaults.settings }
    var settings by remember { mutableStateOf(original) }
    var cameraOverride by remember { mutableStateOf<String?>(null) }
    var cameraMenu by remember { mutableStateOf(false) }
    var names by remember { mutableStateOf<List<String>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val cameras = (state.knownCameras + settings.cameraPresets.keys)
        .distinctBy { it.lowercase(Locale.ROOT) }.sorted()
    val camera = cameraOverride ?: state.currentCamera ?: cameras.firstOrNull()
    val presets = names.orEmpty()
    val dismiss = { if (!saving) close() }

    LaunchedEffect(Unit) {
        runCatching {
            withContext(Dispatchers.IO) {
                Presets.names().filter { runCatching { Presets.load(it) }.isSuccess }
            }
        }.onSuccess { names = it }
            .onFailure { failure = it.message ?: "Could not read presets." }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Camera defaults", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Detail("Default presets apply when a photo without saved edits is first opened.")
                Text("All cameras", style = MaterialTheme.typography.labelMedium)
                DefaultPresetMenu(DefaultPresetChoice(settings.globalPreset), presets, false, photoViewport, !saving) {
                    settings = settings.copy(globalPreset = it.preset)
                }
                if (camera != null) {
                    Text("Camera-specific preset", style = MaterialTheme.typography.labelMedium)
                    Box {
                        Action("$camera ▾", { cameraMenu = !cameraMenu }, enabled = !saving,
                            description = "Choose a camera")
                        EditorDropdown(cameraMenu, { cameraMenu = false }, photoViewport, Modifier) {
                            for (model in cameras) {
                                EditorDropdownItem(model, selected = model.equals(camera, ignoreCase = true)) {
                                    cameraOverride = model
                                    cameraMenu = false
                                }
                            }
                        }
                    }
                    val rule = settings.cameraPresets.entries.firstOrNull { it.key.equals(camera, ignoreCase = true) }
                    DefaultPresetMenu(DefaultPresetChoice(rule?.value, inherits = rule == null),
                        presets, true, photoViewport, !saving) { choice ->
                        settings = settings.withCamera(camera, choice.preset, custom = !choice.inherits)
                    }
                } else {
                    Detail("Open a photo with camera metadata to add a camera-specific preset.")
                }
                Row(
                    Modifier.fillMaxWidth().toggleable(settings.includeRaster, enabled = !saving, role = Role.Checkbox) {
                        settings = settings.copy(includeRaster = it)
                    }.padding(vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(settings.includeRaster, onCheckedChange = null, modifier = Modifier.size(20.dp))
                    Text("Also apply to JPEG and PNG", style = MaterialTheme.typography.bodySmall)
                }
                val error = failure
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                else if (names == null) Detail("Loading presets…")
                else if (presets.isEmpty()) Detail("Save a preset from the Edits menu to use it as a default.")
            }
        },
        confirmButton = {
            Action(if (saving) "Saving…" else "Save defaults", {
                val selection = settings
                saving = true
                scope.launch {
                    val result = runCatching { withContext(Dispatchers.IO) { CameraDefaultsStore.save(selection) } }
                    saving = false
                    result.onSuccess {
                        state.updateCameraDefaults(it)
                        close()
                    }.onFailure { failure = it.message ?: "Could not save camera defaults." }
                }
            }, enabled = !saving && settings != original, primary = true)
        },
        dismissButton = { Action("Cancel", dismiss, enabled = !saving) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

@Composable
private fun DefaultPresetMenu(
    selection: DefaultPresetChoice,
    presets: List<String>,
    allowInherit: Boolean,
    photoViewport: Container,
    enabled: Boolean,
    select: (DefaultPresetChoice) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    fun label(choice: DefaultPresetChoice): String = when {
        choice.inherits -> "Use all-cameras default"
        choice.preset == null -> "No preset"
        choice.preset !in presets -> "${choice.preset} (unavailable)"
        else -> choice.preset
    }
    Box {
        Action("${label(selection)} ▾", { open = !open }, enabled = enabled, description = "Default preset")
        EditorDropdown(open, { open = false }, photoViewport, Modifier) {
            val choices = buildList {
                if (allowInherit) add(DefaultPresetChoice(inherits = true))
                add(DefaultPresetChoice())
                presets.forEach { add(DefaultPresetChoice(it)) }
            }
            for (choice in choices) {
                EditorDropdownItem(label(choice), selected = choice == selection) {
                    select(choice)
                    open = false
                }
            }
        }
    }
}

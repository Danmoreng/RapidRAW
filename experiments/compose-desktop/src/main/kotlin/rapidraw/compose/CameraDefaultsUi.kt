package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private data class DefaultPresetChoice(val preset: String? = null, val inherits: Boolean = false)

@Composable
internal fun CameraDefaultsPanel(state: EditorState, photoViewport: Container, initialCamera: String? = null, close: () -> Unit) {
    val original = state.cameraDefaults.settings
    var settings by remember(original) { mutableStateOf(original) }
    var cameraOverride by remember { mutableStateOf(initialCamera ?: state.currentCamera) }
    var cameraMenu by remember { mutableStateOf(false) }
    var names by remember { mutableStateOf<List<String>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val saving = state.savingCameraDefaults
    val scope = rememberCoroutineScope()
    val cameras = (state.knownCameras + settings.cameraPresets.keys + listOfNotNull(cameraOverride))
        .distinctBy { it.lowercase(Locale.ROOT) }.sorted()
    val camera = cameraOverride ?: cameras.firstOrNull()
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

    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        PanelTitle("Camera defaults")
        Detail("Default presets apply when a photo without saved edits is first opened.")
        Detail("All cameras")
        DefaultPresetMenu(DefaultPresetChoice(settings.globalPreset), presets, false, photoViewport, !saving) {
            settings = settings.copy(globalPreset = it.preset)
        }
        if (camera != null) {
            Detail("Camera-specific preset")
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
        CompactCheckOption("Also apply to JPEG and PNG", settings.includeRaster,
            { settings = settings.copy(includeRaster = it) }, enabled = !saving)
        val error = failure
        if (error != null) Detail(error, error = true)
        else if (names == null) Detail("Loading presets…")
        else if (presets.isEmpty()) Detail("Save a preset from Presets to use it as a default.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Action(if (saving) "Saving…" else "Save defaults", {
                state.saveCameraDefaults(settings) { result ->
                    if (scope.isActive) {
                        result.onSuccess { close() }
                            .onFailure { failure = it.message ?: "Could not save camera defaults." }
                    } else result.onFailure { state.showNotice(it.message ?: "Could not save camera defaults.") }
                }
            }, enabled = !saving && settings != original, primary = true)
            Action("Cancel", dismiss, enabled = !saving)
        }
    }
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

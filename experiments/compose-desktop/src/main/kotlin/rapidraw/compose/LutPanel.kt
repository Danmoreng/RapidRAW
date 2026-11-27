package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LutPanel(state: EditorState, photoViewport: Container, importLut: () -> Unit) {
    val selected = state.edit.lut
    val asset = selected.asset
    var open by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf(emptyList<LutEntry>()) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var assetError by remember(asset) { mutableStateOf<String?>(null) }
    val generation = state.lutLibraryRevision
    LaunchedEffect(generation) {
        runCatching { withContext(Dispatchers.IO) { Luts.entries() } }
            .onSuccess { entries = it; loadError = null }
            .onFailure { loadError = it.message ?: "Could not read the LUT library." }
    }
    LaunchedEffect(asset, generation) {
        assetError = asset?.let { id ->
            runCatching { withContext(Dispatchers.IO) { Luts.prepare(id) } }.exceptionOrNull()
                ?.let { it.message ?: "The saved LUT is unavailable." }
        }
    }

    fun change(transform: (ColorLut) -> ColorLut) {
        val edit = state.edit
        state.changeEdit(edit.copy(lut = transform(edit.lut)))
    }
    val fullName = entries.firstOrNull { it.id == asset }?.name ?: if (asset == null) "No LUT" else "Saved LUT"
    val label = if (fullName.length > 26) fullName.take(25) + "…" else fullName
    FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box {
            Action("$label ▾", { open = !open }, enabled = (asset != null || entries.isNotEmpty()) && !state.cropping,
                description = "Color LUT, $fullName")
            EditorDropdown(open, { open = false }, photoViewport, Modifier) {
                EditorDropdownItem("No LUT", selected = asset == null) {
                    state.selectLut(null)
                    open = false
                }
                for (entry in entries) {
                    EditorDropdownItem(entry.name, selected = asset == entry.id) {
                        state.selectLut(entry.id)
                        open = false
                    }
                }
            }
        }
        Action("Import…", importLut, enabled = state.canCopyEdits, description = "Import color LUT")
    }
    (assetError ?: loadError)?.let { Detail(it, error = true) }
    if (asset != null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Action("Display sRGB", {
                change { it.copy(sceneReferred = false) }
                state.finishEdit()
            }, enabled = !state.cropping, selected = !selected.sceneReferred)
            Action("Scene V-Log", {
                change { it.copy(sceneReferred = true) }
                state.finishEdit()
            }, enabled = !state.cropping, selected = selected.sceneReferred)
        }
        EditSlider("Intensity", selected.intensity, 0f..100f, "${selected.intensity.roundToInt()}%",
            state::finishEdit, trackStart = 0f) { value ->
            change { it.copy(intensity = value) }
        }
    }
}

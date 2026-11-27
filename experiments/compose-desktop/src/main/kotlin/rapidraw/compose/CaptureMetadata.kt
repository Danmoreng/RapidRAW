package rapidraw.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

internal data class CaptureMetadata(
    val date: String? = null,
    val camera: String? = null,
    val lens: String? = null,
) {
    fun accepts(photo: CaptureMetadata): Boolean =
        (date == null || date == photo.date) &&
            (camera == null || camera == photo.camera) &&
            (lens == null || lens == photo.lens)

    fun matchesText(query: String): Boolean =
        listOfNotNull(date, camera, lens).any { it.contains(query, ignoreCase = true) }

    fun writeTo(json: JsonObjectBuilder) {
        date?.let { json.put("capture_date", it) }
        camera?.let { json.put("camera", it) }
        lens?.let { json.put("lens", it) }
    }
}

internal data class CaptureChoices(
    val dates: List<String> = emptyList(),
    val cameras: List<String> = emptyList(),
    val lenses: List<String> = emptyList(),
) {
    companion object {
        fun from(photos: List<Photo>): CaptureChoices {
            val metadata = photos.map(Photo::capture)
            return CaptureChoices(
                metadata.mapNotNull(CaptureMetadata::date).distinct().sortedDescending(),
                metadata.mapNotNull(CaptureMetadata::camera).distinct().sorted(),
                metadata.mapNotNull(CaptureMetadata::lens).distinct().sorted(),
            )
        }
    }
}

@Composable
internal fun CaptureFilters(state: EditorState, viewport: Container, choices: CaptureChoices) {
    val filter = state.captureFilter
    CaptureMenu("All dates", filter.date, choices.dates, viewport) {
        state.filterByCapture(filter.copy(date = it))
    }
    CaptureMenu("All cameras", filter.camera, choices.cameras, viewport) {
        state.filterByCapture(filter.copy(camera = it))
    }
    CaptureMenu("All lenses", filter.lens, choices.lenses, viewport) {
        state.filterByCapture(filter.copy(lens = it))
    }
}

@Composable
private fun CaptureMenu(
    any: String, selected: String?, choices: List<String>, viewport: Container, onSelect: (String?) -> Unit,
) {
    if (choices.isEmpty() && selected == null) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        val label = selected?.let { if (it.length <= 27) it else "${it.take(26)}…" } ?: any
        Action("$label ▾", { expanded = true }, selected = selected != null, description = selected ?: any)
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(260.dp)) {
            EditorDropdownItem(any, selected = selected == null) {
                onSelect(null)
                expanded = false
            }
            for (choice in choices) {
                EditorDropdownItem(choice, selected = choice == selected) {
                    onSelect(choice)
                    expanded = false
                }
            }
        }
    }
}

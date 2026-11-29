package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.awt.Container

@Composable
internal fun ColorLabelDot(label: PhotoColorLabel, accessible: Boolean = true) {
    val color = when (label) {
        PhotoColorLabel.None -> return
        PhotoColorLabel.Red -> Color(0xFFEF4444)
        PhotoColorLabel.Yellow -> Color(0xFFFACC15)
        PhotoColorLabel.Green -> Color(0xFF4ADE80)
        PhotoColorLabel.Blue -> Color(0xFF60A5FA)
        PhotoColorLabel.Purple -> Color(0xFFA78BFA)
    }
    val dot = Modifier.size(7.dp).background(color, CircleShape)
    Box(if (accessible) dot.semantics { contentDescription = "${label.label} color label" } else dot)
}

internal data class TagEditor(val targets: List<PhotoId>, val tags: List<String>)

@Composable
internal fun OrganizePhotosMenu(
    state: EditorState, targets: List<Photo>, viewport: Container, iconButton: Boolean = false,
    openRequest: Int = 0, showTrigger: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<TagEditor?>(null) }
    val commonLabel = targets.map { state.organizationOf(it).color }.distinct().singleOrNull()
    LaunchedEffect(openRequest) { if (openRequest > 0) expanded = true }
    Box {
        val enabled = state.canApplyEdits && targets.isNotEmpty()
        if (showTrigger && iconButton) {
            EditorIconButton(EditorIcon.Tag, "Tags and color labels", { expanded = true },
                enabled = enabled, selected = expanded)
        } else if (showTrigger) {
            Action("Organize ▾", { expanded = true }, enabled = enabled)
        }
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(156.dp)) {
            EditorDropdownItem("Edit tags…", selected = false) {
                expanded = false
                val existing = targets.singleOrNull()?.let(state::organizationOf)?.tags.orEmpty()
                editor = TagEditor(targets.map { it.id }, existing)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            for (label in PhotoColorLabel.entries) {
                EditorDropdownItem(label.label, selected = label == commonLabel,
                    leading = { ColorLabelDot(label, accessible = false) }) {
                    expanded = false
                    state.labelPhotos(targets.map { it.id }, label)
                }
            }
        }
    }
    editor?.let { tags -> EditTagsDialog(state, tags) { editor = null } }
}

@Composable
internal fun ColorLabelsFilter(state: EditorState, viewport: Container) {
    var expanded by remember { mutableStateOf(false) }
    val selected = state.colorFilter
    Box {
        Action("${selected?.label ?: "All colors"} ▾", { expanded = true })
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(142.dp)) {
            EditorDropdownItem("All colors", selected == null) {
                expanded = false
                state.filterByColor(null)
            }
            for (label in PhotoColorLabel.entries) {
                EditorDropdownItem(label.label, label == selected, leading = { ColorLabelDot(label, accessible = false) }) {
                    expanded = false
                    state.filterByColor(label)
                }
            }
        }
    }
}

@Composable
internal fun EditTagsDialog(state: EditorState, editor: TagEditor, close: () -> Unit) {
    val batch = editor.targets.size > 1
    var mode by remember { mutableStateOf(if (batch) TagChange.Add else TagChange.Replace) }
    var input by remember { mutableStateOf(editor.tags.joinToString("\n")) }
    val tags = normalizedPhotoTags(input.lineSequence())
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (batch) "Tags for ${editor.targets.size} photos" else "Edit tags",
            style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (batch) Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Action("Add tags", { mode = TagChange.Add }, selected = mode == TagChange.Add)
                    Action("Remove tags", { mode = TagChange.Remove }, selected = mode == TagChange.Remove)
                }
                OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().focusRequester(focus).shortcutTextEntry(),
                    label = { Text("Tags") }, supportingText = { Text("One tag per line") }, minLines = 3, maxLines = 8)
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        dismissButton = { Action("Cancel", close) },
        confirmButton = {
            Action("Apply", {
                state.tagPhotos(editor.targets, tags, mode)
                close()
            }, enabled = state.canChangePhotoEdits && if (batch) tags.isNotEmpty() else tags != editor.tags)
        },
    )
}

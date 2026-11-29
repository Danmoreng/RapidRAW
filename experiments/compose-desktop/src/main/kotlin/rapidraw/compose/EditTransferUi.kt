package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

internal enum class EditDialog(val label: String) {
    Copy("Copy edits"), Paste("Paste edits"),
}

@Composable
internal fun AdjustmentGroupChoices(
    available: Set<AdjustmentGroup>,
    checked: Set<AdjustmentGroup>,
    onChange: (Set<AdjustmentGroup>) -> Unit,
    enabled: Boolean = true,
) {
    Column {
        for (group in AdjustmentGroup.entries.filter { it in available }) {
            Row(
                Modifier.fillMaxWidth().toggleable(
                    value = group in checked, enabled = enabled, role = Role.Checkbox,
                    onValueChange = { onChange(if (it) checked + group else checked - group) },
                ).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(group in checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.size(20.dp))
                Text(group.label, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.5f),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun TransferDialog(
    state: EditorState, mode: EditDialog, sourcePhoto: Photo? = null, targetPhotos: List<Photo>? = null,
    close: () -> Unit,
) {
    val applying = mode == EditDialog.Paste
    var selection by remember(mode) {
        mutableStateOf(when {
            applying -> state.copiedEdits
            sourcePhoto == null -> EditSelection(state.edit, AdjustmentGroup.standard)
            else -> null
        })
    }
    var groups by remember(selection) { mutableStateOf(selection?.groups.orEmpty()) }
    var marked by remember(mode) { mutableStateOf(state.selected == null) }
    var problem by remember(mode) { mutableStateOf<String?>(null) }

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

    val eligibleTarget = if (targetPhotos != null) state.canModifyPhotos(targetPhotos)
        else if (marked) state.marked.isNotEmpty() else state.selected != null
    AlertDialog(
        onDismissRequest = close,
        title = { Text(mode.label, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                selection?.let { source ->
                    AdjustmentGroupChoices(if (applying) source.groups else AdjustmentGroup.entries.toSet(),
                        groups, { groups = it })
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
                problem?.let { Detail(it, error = true) }
            }
        },
        confirmButton = {
            Action(if (applying) "Apply" else "Copy", {
                selection?.copy(groups = groups)?.let { transfer ->
                    if (!applying) state.copyEdits(transfer)
                    else if (targetPhotos == null) state.applyEdits(transfer, marked)
                    else state.applyEdits(transfer, targetPhotos)
                    close()
                }
            }, enabled = selection != null && groups.isNotEmpty() && (!applying || eligibleTarget), primary = true)
        },
        dismissButton = { Action("Cancel", close) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

internal enum class EditTransferMode(val label: String) {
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
            CompactCheckOption(group.label, group in checked, { value ->
                onChange(if (value) checked + group else checked - group)
            }, enabled)
        }
    }
}

@Composable
internal fun AdjustmentToolChoices(
    groups: Set<AdjustmentGroup>,
    available: Set<AdjustmentTool>,
    checked: Set<AdjustmentTool>,
    onChange: (Set<AdjustmentTool>) -> Unit,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    if (groups.isEmpty()) return
    CompactCheckOption("Show individual tools", expanded, { expanded = it }, enabled)
    if (expanded) {
        Column(Modifier.heightIn(max = 232.dp).verticalScroll(rememberScrollState()).padding(start = 8.dp)) {
            for (group in AdjustmentGroup.entries.filter { it in groups }) {
                Detail(group.label)
                for (tool in AdjustmentTool.entries.filter { it.group == group && it in available }) {
                    CompactCheckOption(tool.label, tool in checked, { value ->
                        onChange(if (value) checked + tool else checked - tool)
                    }, enabled)
                }
            }
        }
    }
}

@Composable
internal fun TransferPanel(
    state: EditorState, mode: EditTransferMode, photos: List<Photo>, close: () -> Unit,
) {
    val applying = mode == EditTransferMode.Paste
    val sourcePhoto = if (applying) null else photos.single()
    var selection by remember(mode) { mutableStateOf(state.copiedEdits.takeIf { applying }) }
    var groups by remember(selection) { mutableStateOf(selection?.groups.orEmpty()) }
    val availableGroups = if (applying) selection?.groups.orEmpty() else AdjustmentGroup.entries.toSet()
    val availableTools = if (applying) selection?.selectedTools.orEmpty() else AdjustmentTool.inGroups(availableGroups)
    var tools by remember(selection) { mutableStateOf(availableTools) }
    val transfer = selection?.copy(groups = groups, tools = tools)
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

    PanelTitle(mode.label)
    if (applying) Detail(photos.singleOrNull()?.name ?: "${photos.size} photos")
    if (sourcePhoto != null) Detail(if (selection == null && problem == null) "Loading edits…" else sourcePhoto.name)
    if (selection != null) {
        AdjustmentGroupChoices(availableGroups, groups, { groups = it })
        AdjustmentToolChoices(groups, availableTools, tools, { tools = it })
    }
    problem?.let { Detail(it, error = true) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Action(if (applying) "Apply" else "Copy", {
            if (transfer != null) {
                if (applying) state.applyEdits(transfer, photos) else state.copyEdits(transfer)
                close()
            }
        }, enabled = transfer?.selectedTools?.isNotEmpty() == true && (!applying || state.canModifyPhotos(photos)), primary = true)
        Action("Cancel", close)
    }
}

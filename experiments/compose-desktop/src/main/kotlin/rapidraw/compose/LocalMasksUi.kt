package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Container
import java.util.Locale
import androidx.compose.ui.graphics.Color

@Composable
internal fun LocalMasksPanel(state: EditorState, viewport: Container) {
    val index = state.selectedMask
    val tool = state.maskTool
    val mask = index?.let { state.localMasks.getOrNull(it) }
    val canAdd = state.localMasks.size < maximumLocalMasks
    var renaming by remember(state.localMasks.size) { mutableStateOf<Int?>(null) }
    val automaticReady = state.maskModels != null && state.maskRuntimeReady
    val groups = listOf(
        "AI" to listOf(MaskKind.Subject, MaskKind.Foreground),
        "Draw" to listOf(MaskKind.Brush, MaskKind.Linear, MaskKind.Radial),
        "Ranges" to listOf(MaskKind.Color, MaskKind.Luminance),
    )
    for ((group, kinds) in groups) {
        MaskMessage(group)
        FlowRow(maxItemsInEachRow = 3, horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (kind in kinds) {
                val label = when (kind) {
                    MaskKind.Linear -> "Linear"
                    MaskKind.Radial -> "Radial"
                    else -> kind.label.replace(" range", "", ignoreCase = true)
                }
                val icon = when (kind) {
                    MaskKind.Subject -> EditorIcon.MaskSubject
                    MaskKind.Foreground -> EditorIcon.MaskForeground
                    MaskKind.Brush -> EditorIcon.MaskBrush
                    MaskKind.Linear -> EditorIcon.MaskLinear
                    MaskKind.Radial -> EditorIcon.MaskRadial
                    MaskKind.Color -> EditorIcon.Pipette
                    MaskKind.Luminance -> EditorIcon.MaskLevels
                }
                val available = !kind.automatic || automaticReady
                val item: @Composable () -> Unit = {
                    EditorIconButton(icon, "New ${kind.label.lowercase(Locale.ROOT)}", { state.startMask(kind) },
                        enabled = canAdd && available, selected = index == null && tool == kind, value = label, iconSize = 14.dp)
                }
                if (available) item() else FullLabelTooltip("Install automatic mask models in Settings.", item)
            }
            if (group == "Ranges") EditorIconButton(EditorIcon.MaskWhole, "New whole-image mask",
                state::addWholeImageMask, enabled = canAdd, value = "Whole image", iconSize = 14.dp)
        }
        if (group == "AI" && !automaticReady) Action("Model settings…", state::showMaskModelSettings)
    }
    if (state.copiedLocalMask != null) Action("Paste mask", state::pasteLocalMask, enabled = canAdd)
    state.automaticMaskWork?.let { pending ->
        MaskMessage("Selecting ${pending.label.lowercase(Locale.ROOT)}…")
        Action("Cancel", state::cancelAutomaticMask)
    }
    if (state.preparingMask && state.automaticMaskWork == null) MaskMessage("Preparing subject selection…")
    state.automaticMaskStatus?.let { MaskMessage(it) }
    if (state.localMasks.isNotEmpty()) MaskMessage("Masks")
    state.localMasks.forEachIndexed { id, layer ->
        MaskListRow(state, viewport, id, layer, index == id, canAdd, renaming == id,
            beginRename = { renaming = id }, endRename = { renaming = null })
    }
    if (tool != null) {
        MaskMessage(when (tool) {
            MaskKind.Brush -> when (state.maskCombine) {
                MaskCombine.Add -> "Paint the area to add."
                MaskCombine.Subtract -> "Paint the area to subtract."
                MaskCombine.Intersect -> "Paint the overlap to keep."
                null -> "Paint over the area to adjust."
            }
            MaskKind.Linear -> "Drag from the strongest effect toward the unmasked area."
            MaskKind.Radial -> "Drag from the center to the outer edge."
            MaskKind.Subject -> "Click the subject or draw a box around it."
            MaskKind.Foreground -> "Select the main foreground automatically."
            MaskKind.Color -> "Click the color you want to select."
            MaskKind.Luminance -> "Click an area with the brightness you want to select."
        })
    }
    if (tool == MaskKind.Brush) {
        if (mask != null && state.maskCombine == null) Action("Eraser", state::toggleMaskEraser, selected = state.eraseMask)
        EditSlider("Brush diameter", state.maskRadius * 200f, 0.6f..40f,
            SliderFormat.FinePercent, {}, defaultValue = defaultMaskBrushRadius * 200f) {
            state.resizeMaskBrush(it / 200f)
        }
        EditSlider("Brush feather", state.maskFeather * 100f, 0f..100f, SliderFormat.Percent, {},
            defaultValue = defaultMaskBrushFeather * 100f) {
            state.changeMaskBrushFeather(it / 100f)
        }
    }
    if (mask != null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val kind = mask.shape.kind
            if (kind != null && tool == null && state.automaticMaskWork == null) {
                Action(when (kind) {
                    MaskKind.Brush -> "Paint"
                    MaskKind.Subject, MaskKind.Foreground -> "Reselect"
                    else -> "Redraw"
                }, { state.startMask(kind, index) }, enabled = !kind.automatic || state.maskModels != null && state.maskRuntimeReady)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (operation in MaskCombine.entries) {
                Action(operation.label, { state.startMaskRefinement(operation) },
                    enabled = mask.refinements.size < maximumMaskRefinements, selected = state.maskCombine == operation,
                    description = "${operation.label} with brush")
            }
        }
        MaskMessage("Limit to a sampled range")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Action("Pick color", { state.startMask(MaskKind.Color, index) }, selected = tool == MaskKind.Color)
            Action("Pick luminance", { state.startMask(MaskKind.Luminance, index) }, selected = tool == MaskKind.Luminance)
        }
        for ((rangeKind, name) in listOf(MaskKind.Color to "Color", MaskKind.Luminance to "Luminance")) {
            val sample = mask.ranges[rangeKind] ?: continue
            MaskPercent("$name tolerance", sample.tolerance, 0f..100f, state::finishEdit,
                defaultValue = defaultMaskRangeTolerance) {
                state.updateMaskTolerance(rangeKind, it)
            }
            Action("Clear ${name.lowercase(Locale.ROOT)} range", { state.clearMaskRange(rangeKind) })
        }
        val gradient = mask.shape as? MaskShape.Gradient
        if (gradient?.kind == MaskKind.Radial) {
            MaskPercent("Radial feather", gradient.feather, 0f..100f, state::finishEdit,
                defaultValue = defaultRadialFeather) { value ->
                state.updateMask(preview = true) { it.copy(shape = gradient.copy(feather = value)) }
            }
        }
        MaskPercent("Opacity", mask.opacity, 0f..100f, state::finishEdit, defaultValue = defaultMaskOpacity) { value ->
            state.updateMask(preview = true) { it.copy(opacity = value) }
        }
        EditSlider("Local exposure", mask.exposure, -5f..5f,
            SliderFormat.Exposure, state::finishEdit, palette = SliderPalette.tone) { value ->
            state.updateMask(preview = true) { it.copy(exposure = value) }
        }
        MaskPercent("Local contrast", mask.contrast, -100f..100f, state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(contrast = value) }
        }
        MaskPercent("Local highlights", mask.highlights, -100f..100f, state::finishEdit, palette = SliderPalette.tone) { value ->
            state.updateMask(preview = true) { it.copy(highlights = value) }
        }
        MaskPercent("Local shadows", mask.shadows, -100f..100f, state::finishEdit, palette = SliderPalette.tone) { value ->
            state.updateMask(preview = true) { it.copy(shadows = value) }
        }
        MaskPercent("Local saturation", mask.saturation, -100f..100f, state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(saturation = value) }
        }
    }
    if (tool != null || mask != null) Action("Done", state::finishMasks)
}

@Composable
private fun MaskListRow(
    state: EditorState, viewport: Container, id: Int, layer: LocalMask, selected: Boolean, canAdd: Boolean,
    renaming: Boolean, beginRename: () -> Unit, endRename: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp))
        .background(if (selected) colors.surfaceVariant else Color.Transparent),
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (renaming) {
            MaskNameField(layer.label, onSave = { name ->
                if (name != layer.label) state.updateMask(index = id) { it.copy(name = name) }
                endRename()
            }, onCancel = endRename)
        } else {
            Text(layer.label, Modifier.weight(1f).clickable { state.selectMask(id) }.padding(5.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                color = if (layer.enabled) colors.onSurface else colors.onSurfaceVariant)
            CompactCheckMark(layer.enabled, Modifier
                .toggleable(layer.enabled, role = Role.Checkbox, onValueChange = { checked ->
                    state.updateMask(index = id) { it.copy(enabled = checked) }
                }).semantics { contentDescription = "Enable ${layer.label}" })
            EditorIconButton(EditorIcon.Eye, "Overlay for ${layer.label}", {
                if (selected) state.toggleMaskOverlay() else state.selectMask(id)
            }, selected = selected && state.showMaskOverlay)
            Box {
                EditorIconButton(EditorIcon.More, "Actions for ${layer.label}", { menu = true }, selected = menu)
                EditorDropdown(menu, { menu = false }, viewport, Modifier.widthIn(min = 165.dp)) {
                    fun apply(action: () -> Unit) { menu = false; action() }
                    EditorDropdownItem("Rename…", selected = false) { apply(beginRename) }
                    EditorDropdownItem("Invert", selected = layer.inverted) {
                        apply { state.updateMask(index = id) { it.copy(inverted = !it.inverted) } }
                    }
                    EditorDropdownItem("Duplicate", selected = false, enabled = canAdd) {
                        apply { state.duplicateLocalMask(id, invert = false) }
                    }
                    EditorDropdownItem("Duplicate and invert", selected = false, enabled = canAdd) {
                        apply { state.duplicateLocalMask(id, invert = true) }
                    }
                    EditorDropdownItem("Copy mask", selected = false) { apply { state.copyLocalMask(id) } }
                    EditorDropdownItem("Remove mask", selected = false) { apply { state.removeMask(id) } }
                }
            }
            EditorIconButton(EditorIcon.Trash, "Remove ${layer.label}", { state.removeMask(id) })
        }
    }
}

@Composable
private fun RowScope.MaskNameField(
    name: String, onSave: (String) -> Unit, onCancel: () -> Unit,
) {
    var draft by remember { mutableStateOf(name) }
    val focus = remember { FocusRequester() }
    val valid = draft.isNotBlank()
    val save = { if (valid) onSave(draft.trim()) }
    CompactTextField(draft, { draft = it.take(80) }, "Mask name",
        modifier = Modifier.weight(1f).focusRequester(focus).onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.Enter, Key.NumPadEnter -> { save(); true }
                Key.Escape -> { onCancel(); true }
                else -> false
            }
        }, isError = !valid)
    EditorIconButton(EditorIcon.Confirm, "Save mask name", save, enabled = valid)
    EditorIconButton(EditorIcon.Cancel, "Cancel mask rename", onCancel)
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
private fun MaskMessage(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun MaskPercent(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, finish: () -> Unit,
    defaultValue: Float = 0f, palette: List<Color> = emptyList(), change: (Float) -> Unit,
) {
    EditSlider(label, value * 100f, range, SliderFormat.Percent, finish,
        defaultValue = defaultValue * 100f, palette = palette) { change(it / 100f) }
}

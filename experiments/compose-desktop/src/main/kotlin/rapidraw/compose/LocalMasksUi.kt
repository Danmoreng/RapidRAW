package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun LocalMasksPanel(state: EditorState) {
    val index = state.selectedMask
    val tool = state.maskTool
    val mask = index?.let { state.localMasks.getOrNull(it) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (kind in MaskKind.entries) {
            val label = when (kind) {
                MaskKind.Brush -> "+ Brush"
                MaskKind.Linear -> "+ Linear"
                MaskKind.Radial -> "+ Radial"
            }
            Action(label, { state.startMask(kind) }, enabled = state.localMasks.size < maximumLocalMasks,
                selected = index == null && tool == kind, description = "New ${kind.label.lowercase(Locale.ROOT)}")
        }
    }
    if (state.localMasks.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            state.localMasks.forEachIndexed { id, layer ->
                val title = "${id + 1}. ${layer.shape.kind.label}"
                Action(title, { state.selectMask(id) }, selected = index == id, description = title)
            }
        }
    }
    if (tool != null) {
        Text(when (tool) {
            MaskKind.Brush -> "Paint over the area to adjust."
            MaskKind.Linear -> "Drag from the strongest effect toward the unmasked area."
            MaskKind.Radial -> "Drag from the center to the outer edge."
        }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
    if (tool == MaskKind.Brush) {
        if (mask != null) Action("Eraser", state::toggleMaskEraser, selected = state.eraseMask)
        EditSlider("Brush diameter", state.maskRadius * 200f, 0.6f..40f,
            "${(state.maskRadius * 200f).roundToInt()}%", {}) { state.resizeMaskBrush(it / 200f) }
        EditSlider("Brush feather", state.maskFeather * 100f, 0f..100f, "${(state.maskFeather * 100f).roundToInt()}%", {}) {
            state.changeMaskBrushFeather(it / 100f)
        }
    }
    if (mask != null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (tool == null) {
                Action(if (mask.shape.kind == MaskKind.Brush) "Paint" else "Redraw",
                    { state.startMask(mask.shape.kind, index) })
            }
            Action("Overlay", state::toggleMaskOverlay, selected = state.showMaskOverlay)
            Action("Enabled", { state.updateMask { it.copy(enabled = !it.enabled) } }, selected = mask.enabled)
            Action("Invert", { state.updateMask { it.copy(inverted = !it.inverted) } }, selected = mask.inverted)
            Action("Remove", state::removeMask)
        }
        val gradient = mask.shape as? MaskShape.Gradient
        if (gradient?.kind == MaskKind.Radial) {
            MaskPercent("Radial feather", gradient.feather, 0f..100f, state::finishEdit) { value ->
                state.updateMask(preview = true) { it.copy(shape = gradient.copy(feather = value)) }
            }
        }
        MaskPercent("Opacity", mask.opacity, 0f..100f, state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(opacity = value) }
        }
        EditSlider("Local exposure", mask.exposure, -5f..5f,
            String.format(Locale.ROOT, "%+.2f EV", mask.exposure), state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(exposure = value) }
        }
        MaskPercent("Local contrast", mask.contrast, -100f..100f, state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(contrast = value) }
        }
        MaskPercent("Local highlights", mask.highlights, -100f..100f, state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(highlights = value) }
        }
        MaskPercent("Local shadows", mask.shadows, -100f..100f, state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(shadows = value) }
        }
        MaskPercent("Local saturation", mask.saturation, -100f..100f, state::finishEdit) { value ->
            state.updateMask(preview = true) { it.copy(saturation = value) }
        }
    }
    if (tool != null || mask != null) Action("Done", state::finishMasks)
}

@Composable
private fun MaskPercent(label: String, value: Float, range: ClosedFloatingPointRange<Float>, finish: () -> Unit,
    change: (Float) -> Unit) {
    val percent = value * 100f
    EditSlider(label, percent, range, "${percent.roundToInt()}%", finish) { change(it / 100f) }
}

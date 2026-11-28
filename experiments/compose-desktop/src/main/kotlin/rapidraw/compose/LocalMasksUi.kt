package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import java.util.Locale
import androidx.compose.ui.graphics.Color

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
                MaskKind.Subject -> "+ Subject"
                MaskKind.Foreground -> "+ Foreground"
                MaskKind.Color -> "+ Color"
                MaskKind.Luminance -> "+ Luminance"
            }
            val available = !kind.automatic || state.maskModels != null && state.maskRuntimeReady
            Action(label, { state.startMask(kind) }, enabled = state.localMasks.size < maximumLocalMasks && available,
                selected = index == null && tool == kind, description = "New ${kind.label.lowercase(Locale.ROOT)}")
        }
    }
    if (state.maskModels == null) {
        val progress = state.maskDownloadProgress
        when {
            !state.maskRuntimeReady -> MaskMessage("Automatic masks need ONNX Runtime.")
            progress != null -> {
                MaskMessage(if (progress.total == 0L) "Preparing model download…"
                    else "Downloading models · ${progress.downloaded / 1_000_000} / ${progress.total / 1_000_000} MB")
                Action("Pause download", state::pauseMaskDownload)
            }
            else -> Action("Download models · ${state.maskModelMegabytes} MB", state::downloadMaskModels)
        }
    }
    state.automaticMaskWork?.let { pending ->
        MaskMessage("Selecting ${pending.label.lowercase(Locale.ROOT)}…")
        Action("Cancel", state::cancelAutomaticMask)
    }
    if (state.preparingMask && state.automaticMaskWork == null) MaskMessage("Preparing subject selection…")
    state.automaticMaskStatus?.let { MaskMessage(it) }
    if (state.localMasks.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            state.localMasks.forEachIndexed { id, layer ->
                val title = "${id + 1}. ${layer.label}"
                Action(title, { state.selectMask(id) }, selected = index == id, description = title)
            }
        }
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
            Action("Overlay", state::toggleMaskOverlay, selected = state.showMaskOverlay)
            Action("Enabled", { state.updateMask { it.copy(enabled = !it.enabled) } }, selected = mask.enabled)
            Action("Invert", { state.updateMask { it.copy(inverted = !it.inverted) } }, selected = mask.inverted)
            Action("Remove", state::removeMask)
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
            if (mask.shape != MaskShape.Whole || mask.ranges.color != null && mask.ranges.luminance != null) {
                Action("Clear ${name.lowercase(Locale.ROOT)} range", { state.clearMaskRange(rangeKind) })
            }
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

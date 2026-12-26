package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun HealingControls(state: EditorState) {
    val copying = state.copyingPhoto
    val busy = state.findingHealingSource
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Action("Heal", { state.setPhotoBrush(false) }, enabled = !busy, selected = !copying)
        Action("Copy from photo", { state.setPhotoBrush(true) }, enabled = !busy, selected = copying)
    }
    if (copying) {
        val source = state.brushPhoto
        Detail(when {
            source == null -> "Source · None selected in filmstrip"
            state.loadingBrushPhoto -> "Loading ${source.name}…"
            !state.brushReady -> "Source unavailable · ${source.name}"
            else -> "Source · ${source.name}"
        })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Action("Previous", { state.step(-1) }, enabled = !busy && state.canStep(-1), description = "Previous source")
            Action("Next", { state.step(1) }, enabled = !busy && state.canStep(1), description = "Next source")
            CompactCheckOption("Show source", state.showingBrushSource, state::showBrushSource,
                enabled = !busy && state.brushReady, modifier = Modifier)
        }
    }
    val diameter = state.brushRadius * 200f
    EditSlider("Diameter", diameter, 0.6f..8f, SliderFormat.FinePercent, {},
        defaultValue = defaultHealingBrushRadius * 200f) { state.resizeHealingBrush(it / 200f) }
    if (!copying) Detail(if (busy) "Finding a matching source…" else "Automatic source")
    else if (busy) Detail("Copying area…")
    val healing = state.session?.current?.healing ?: HealingRecipe.Empty
    val count = healing.strokeCount
    var selected by remember(count) { mutableIntStateOf(count - 1) }
    val turns = state.edit.quarterTurns
    val placement = healing.placement(selected, turns)
    if (placement != null && !state.showingBrushSource && !busy) key(selected, count, placement.name) {
        val name = placement.name.takeUnless { it == state.brushPhoto?.path?.fileName?.toString() }
        Detail(listOfNotNull("Copied area ${selected + 1}", name).joinToString(" · "))
        val x = placement.limitX.toFloat()
        val y = placement.limitY.toFloat()
        if (x > 0) EditSlider("Move X (px)", placement.x.toFloat(), -x..x, SliderFormat.Signed, state::finishEdit) {
            state.adjustPhotoStroke(selected, placement.copy(x = it.roundToInt()))
        }
        if (y > 0) EditSlider("Move Y (px)", placement.y.toFloat(), -y..y, SliderFormat.Signed, state::finishEdit) {
            state.adjustPhotoStroke(selected, placement.copy(y = it.roundToInt()))
        }
        EditSlider("Feather", placement.feather * 100f, 0f..100f, SliderFormat.Percent, state::finishEdit,
            defaultValue = 35f) { state.adjustPhotoStroke(selected, placement.copy(feather = it / 100f)) }
    }
    var showingStrokes by remember(count == 0) { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        CompactCheckOption("Show strokes ($count)", showingStrokes, { showingStrokes = it },
            enabled = count > 0, modifier = Modifier)
        Action("Clear strokes", state::clearHealing, enabled = count > 0 && !state.findingHealingSource)
    }
    if (showingStrokes) {
        for (index in count - 1 downTo 0) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                val copy = healing.placement(index, turns)
                Box(Modifier.weight(1f)) {
                    if (copy == null) Detail("Stroke ${index + 1}")
                    else Action("${index + 1} · ${copy.name}", {
                        selected = index
                        state.showBrushSource(false)
                    }, selected = index == selected, enabled = !busy)
                }
                EditorIconButton(EditorIcon.Trash, "Remove stroke ${index + 1}", { state.removeHealingStroke(index) },
                    enabled = !state.findingHealingSource)
            }
        }
    }
}

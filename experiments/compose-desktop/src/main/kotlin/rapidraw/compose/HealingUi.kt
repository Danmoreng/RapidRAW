package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun HealingControls(state: EditorState) {
    val diameter = state.brushRadius * 200f
    EditSlider("Diameter", diameter, 0.6f..8f, SliderFormat.FinePercent, {},
        defaultValue = defaultHealingBrushRadius * 200f) { state.resizeHealingBrush(it / 200f) }
    Detail(if (state.findingHealingSource) "Finding a matching source…" else "Automatic source")
    val healing = state.session?.current?.healing ?: HealingRecipe.Empty
    val count = remember(healing) { healing.strokeCount }
    var showingStrokes by remember(count == 0) { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Action(if (showingStrokes) "Hide strokes" else "Strokes ($count) ▾", { showingStrokes = !showingStrokes },
            enabled = count > 0, selected = showingStrokes)
        Action("Clear strokes", state::clearHealing, enabled = count > 0 && !state.findingHealingSource)
    }
    if (showingStrokes) {
        for (index in count - 1 downTo 0) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.weight(1f)) { Detail("Stroke ${index + 1}") }
                EditorIconButton(EditorIcon.Trash, "Remove stroke ${index + 1}", { state.removeHealingStroke(index) },
                    enabled = !state.findingHealingSource)
            }
        }
    }
}

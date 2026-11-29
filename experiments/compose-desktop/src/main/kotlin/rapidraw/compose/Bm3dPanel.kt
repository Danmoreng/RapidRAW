package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun Bm3dPanel(state: EditorState) {
    val current = state.edit.bm3d
    var method by remember(current) { mutableStateOf(current.method) }
    var strength by remember(current) {
        mutableFloatStateOf(if (current.enabled) current.strength else current.method.defaultStrength)
    }
    if (current.enabled) {
        val status = if (state.bm3dReady) "Applied" else "Saved"
        Detail("$status · ${current.method.label} ${current.strength.roundToInt()}%")
        if (state.bm3dUsedCpuFallback) Detail("Processed on CPU after a GPU failure.")
    }
    if (state.bm3dRunning) {
        Bm3dStatus(state)
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (choice in DenoiseMethod.entries) {
            Action(choice.label, {
                method = choice
                strength = if (current.enabled && current.method == choice) current.strength else choice.defaultStrength
            }, selected = choice == method)
        }
    }
    val modelReady = method != DenoiseMethod.Nind || state.photoModelReady(PhotoModel.Nind) && state.photoModelRuntimeReady
    if (!modelReady) {
        Detail("NIND needs an optional model.")
        Action("Model settings…", state::showMaskModelSettings)
    }
    EditSlider("Strength", strength, 1f..100f, SliderFormat.Percent, {}, defaultValue = method.defaultStrength) {
        strength = it.roundToInt().toFloat()
    }
    val draft = Bm3dSettings(strength, method)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Action("Apply to preview", { state.applyBm3d(draft) }, primary = true,
            enabled = modelReady && state.canUseBm3d && (draft != current || !state.bm3dReady))
        if (current.enabled) Action("Remove denoising", state::removeBm3d)
    }
}

@Composable
internal fun Bm3dStatus(state: EditorState) {
    val method = state.runningDenoiseMethod.label
    val label = when {
        state.bm3dCancelling -> "Cancelling…"
        state.bm3dCpuFallback -> "$method on CPU · ${(state.bm3dProgress * 100).roundToInt()}%"
        state.bm3dProgress > 0f -> "$method ${(state.bm3dProgress * 100).roundToInt()}%"
        else -> "Preparing $method…"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Action("Cancel", state::cancelBm3d, enabled = !state.bm3dCancelling, description = "Cancel denoising")
        }
        if (state.bm3dProgress > 0f) {
            LinearProgressIndicator(progress = { state.bm3dProgress }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

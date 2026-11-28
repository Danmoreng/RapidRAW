package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.awt.Container
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private val hueColors = (0..6).map { Color.hsv((it * 60f).mod(360f), 1f, 1f) }

@Composable
internal fun GradingPanel(state: EditorState, photoViewport: Container) {
    var range by remember { mutableStateOf(GradeRange.Shadows) }
    var open by remember { mutableStateOf(false) }
    val grading = state.edit.grading
    val wheel = grading[range]

    fun updateGrading(transform: (ColorGrading) -> ColorGrading) {
        val edit = state.edit
        state.changeEdit(edit.copy(grading = transform(edit.grading)))
    }
    fun updateWheel(transform: (GradeWheel) -> GradeWheel) {
        updateGrading { it.withWheel(range, transform(it[range])) }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Box {
            Action("${range.name} ▾", { open = !open }, description = "Color grading range")
            EditorDropdown(open, { open = false }, photoViewport, Modifier) {
                for (item in GradeRange.entries) {
                    EditorDropdownItem(item.name, item == range) {
                        range = item
                        open = false
                    }
                }
            }
        }
        Action("Reset wheel", {
            updateWheel { GradeWheel() }
            state.finishEdit()
        }, enabled = wheel != GradeWheel(), description = "Reset ${range.name.lowercase()} wheel")
    }

    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        GradingWheel(
            wheel, range, state.selected?.path, state::finishEdit,
        ) { hue, saturation ->
            updateWheel { it.copy(hue = hue ?: it.hue, saturation = saturation) }
        }
    }
    key(range) {
        HueSlider("Hue", wheel.hue, state::finishEdit) { value ->
            updateWheel { it.copy(hue = value) }
        }
        EditSlider("Saturation", wheel.saturation, 0f..100f, SliderFormat.Number,
            state::finishEdit, palette = SliderPalette.saturation(wheel.hue)) { value ->
            updateWheel { it.copy(saturation = value) }
        }
        EditSlider("Luminance", wheel.luminance, -100f..100f, SliderFormat.Signed, state::finishEdit, palette = SliderPalette.tone) { value ->
            updateWheel { it.copy(luminance = value) }
        }
        if (range != GradeRange.Global) {
            EditSlider("Blending", grading.blending, 0f..100f, SliderFormat.Number, state::finishEdit,
                defaultValue = defaultGradingBlending) { value ->
                updateGrading { it.copy(blending = value) }
            }
            EditSlider("Balance", grading.balance, -100f..100f, SliderFormat.Signed, state::finishEdit) { value ->
                updateGrading { it.copy(balance = value) }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun GradingWheel(
    wheel: GradeWheel,
    range: GradeRange,
    photo: Path?,
    finish: () -> Unit,
    change: (hue: Float?, saturation: Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val latestChange by rememberUpdatedState(change)
    val latestFinish by rememberUpdatedState(finish)
    Canvas(
        Modifier.size(142.dp)
            .semantics { contentDescription = "${range.name} color wheel. Angle sets hue and distance sets saturation." }
            .pointerInput(range, photo) {
                val inset = 7.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val radius = (minOf(center.x, center.y) - inset).coerceAtLeast(1f)
                    if (currentEvent.button != null && currentEvent.button != PointerButton.Primary) return@awaitEachGesture
                    if ((down.position - center).getDistance() > radius + inset) return@awaitEachGesture

                    fun apply(position: Offset) {
                        val point = position - center
                        val length = hypot(point.x, point.y)
                        val deadZone = 1.dp.toPx()
                        val hue = if (length <= deadZone) null
                                  else (atan2(point.y, point.x) * (180f / PI.toFloat())).roundToInt().mod(360).toFloat()
                        val saturation = if (hue == null) 0f else (100f * length / radius).coerceAtMost(100f)
                        latestChange(hue, saturation)
                    }

                    down.consume()
                    try {
                        apply(down.position)
                        while (true) {
                            val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!pointer.pressed) break
                            if (pointer.position != pointer.previousPosition) apply(pointer.position)
                            pointer.consume()
                        }
                    } finally {
                        latestFinish()
                    }
                }
            },
    ) {
        val radius = (size.minDimension / 2f - 7.dp.toPx()).coerceAtLeast(1f)
        drawCircle(Brush.sweepGradient(hueColors, center), radius)
        val neutral = Color(0xFF999999)
        drawCircle(Brush.radialGradient(listOf(neutral, neutral.copy(alpha = 0f)), center, radius), radius)
        drawCircle(colors.outline, radius, style = Stroke(1.dp.toPx()))
        val angle = wheel.hue * (PI.toFloat() / 180f)
        val distance = radius * wheel.saturation / 100f
        val handle = center + Offset(distance * cos(angle), distance * sin(angle))
        drawCircle(Color.Black, 6.dp.toPx(), handle)
        drawCircle(Color.White, 5.dp.toPx(), handle, style = Stroke(1.5.dp.toPx()))
    }
}

@Composable
internal fun HueSlider(label: String, hue: Float, onFinish: () -> Unit, onChange: (Float) -> Unit) {
    EditSlider(label, hue, 0f..359f, SliderFormat.Hue, onFinish, palette = SliderPalette.hue) { value ->
        onChange(value.roundToInt().toFloat())
    }
}

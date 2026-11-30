package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.awt.Container
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

@Composable
internal fun ColorTools(state: EditorState, workspace: WorkspaceUi, photoViewport: Container) {
    val monochrome = state.edit.monochrome.enabled
    if (monochrome) ToolPanel(ToolSection.Monochrome, workspace, state) { MonochromePanel(state, photoViewport) }
    ToolPanel(ToolSection.Curves, workspace, state) { CurvePanel(state, workspace) }
    if (monochrome) {
        ToolPanel(ToolSection.Mixer, workspace, state, "Black & white mixer") { MonochromeMixer(state, workspace, photoViewport) }
        ToolPanel(ToolSection.Grading, workspace, state, "Toning") { MonochromeToningPanel(state, photoViewport) }
    } else {
        ToolPanel(ToolSection.Mixer, workspace, state) { MixerPanel(state, workspace, photoViewport) }
        ToolPanel(ToolSection.Grading, workspace, state) { GradingPanel(state, photoViewport) }
    }
}

@Composable
private fun CurvePanel(state: EditorState, workspace: WorkspaceUi) {
    val channel = workspace.layout.curveChannel
    var selected by remember(channel, state.selected?.path) { mutableStateOf<Int?>(null) }
    val points = state.edit.curves[channel.ordinal].ifEmpty { CurveChannel.identity }
    val selection = selected?.takeIf { it in points.indices }
    val onChange = { value: List<CurvePoint> -> state.changeEdit(state.edit.withCurve(channel, value)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (item in CurveChannel.entries) {
            Action(item.label, { workspace.update { copy(curveChannel = item) } },
                selected = item == channel, description = "${item.label} curve")
        }
    }
    val colors = MaterialTheme.colorScheme
    val line = when (channel) {
        CurveChannel.Master -> colors.onSurface
        CurveChannel.Red -> Color(0xFFF48B86)
        CurveChannel.Green -> Color(0xFF86D7AA)
        CurveChannel.Blue -> Color(0xFF8EBBF5)
    }
    val latestPoints by rememberUpdatedState(points)
    val change by rememberUpdatedState(onChange)
    Canvas(
        Modifier.fillMaxWidth().height(136.dp)
            .semantics { contentDescription = "${channel.label} point curve. Click to add a point and drag to adjust it." }
            .pointerInput(channel, state.selected?.path) {
                val inset = 7.dp.toPx()
                val hit = 9.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                    val width = (size.width - inset * 2).coerceAtLeast(1f)
                    val height = (size.height - inset * 2).coerceAtLeast(1f)
                    fun input(position: Offset) = CurvePoint(
                        ((position.x - inset) / width).coerceIn(0f, 1f),
                        (1f - (position.y - inset) / height).coerceIn(0f, 1f),
                    )
                    val original = latestPoints
                    val at = input(down.position)
                    fun distance(p: CurvePoint) = hypot((p.x - at.x) * width, (p.y - at.y) * height)
                    val nearest = original.indices.minBy { distance(original[it]) }
                    val grabbed = distance(original[nearest]) <= hit
                    if (!grabbed && original.size == CurveChannel.MAX_POINTS) return@awaitEachGesture
                    val index = if (grabbed) nearest else original.indexOfFirst { it.x > at.x }.let {
                        if (it > 0) it else original.lastIndex
                    }
                    if (!grabbed && original[index].x - original[index - 1].x < 0.0061f) return@awaitEachGesture
                    val anchor = if (grabbed) original[nearest] else at
                    val working = original.toMutableList().apply { if (!grabbed) add(index, at) }
                    fun move(to: CurvePoint) {
                        val x = when (index) {
                            0 -> 0f
                            working.lastIndex -> 1f
                            else -> {
                                val left = working[index - 1].x + 0.003f
                                val right = working[index + 1].x - 0.003f
                                if (left <= right) to.x.coerceIn(left, right) else working[index].x
                            }
                        }
                        working[index] = CurvePoint(x, to.y.coerceIn(0f, 1f))
                        change(working.toList())
                    }
                    selected = index
                    down.consume()
                    try {
                        if (!grabbed) move(at)
                        while (true) {
                            val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!pointer.pressed) break
                            val here = input(pointer.position)
                            move(CurvePoint(anchor.x + here.x - at.x, anchor.y + here.y - at.y))
                            pointer.consume()
                        }
                    } finally {
                        state.finishEdit()
                    }
                }
            },
    ) {
        val inset = 7.dp.toPx()
        val width = (size.width - inset * 2).coerceAtLeast(1f)
        val height = (size.height - inset * 2).coerceAtLeast(1f)
        fun coordinate(x: Float, y: Float) = Offset(inset + width * x, inset + height * (1f - y))
        drawRect(colors.background, Offset(inset, inset), Size(width, height))
        for (i in 0..4) {
            val at = i / 4f
            drawLine(colors.outlineVariant, coordinate(at, 0f), coordinate(at, 1f))
            drawLine(colors.outlineVariant, coordinate(0f, at), coordinate(1f, at))
        }
        drawLine(colors.outlineVariant, coordinate(0f, 0f), coordinate(1f, 1f))
        val path = Path()
        for (i in 0..80) {
            val x = i / 80f
            val at = coordinate(x, curveY(points, x))
            if (i == 0) path.moveTo(at.x, at.y) else path.lineTo(at.x, at.y)
        }
        drawPath(path, line, style = Stroke(width = 1.5.dp.toPx()))
        points.forEachIndexed { index, point ->
            val at = coordinate(point.x, point.y)
            drawCircle(line, 4.dp.toPx(), at)
            if (index != selection) drawCircle(colors.background, 2.5.dp.toPx(), at)
        }
    }
    selection?.let {
        val point = points[it]
        Detail("Input ${(point.x * 255f).roundToInt()}  ·  Output ${(point.y * 255f).roundToInt()}")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Action("Remove point", {
            selection?.let { index -> onChange(points.filterIndexed { i, _ -> i != index }) }
            selected = null
            state.finishEdit()
        }, enabled = selection != null && selection in 1 until points.lastIndex)
        Action("Reset", {
            onChange(CurveChannel.identity)
            selected = null
            state.finishEdit()
        }, enabled = points != CurveChannel.identity, description = "Reset ${channel.label} curve")
    }
}

// Same monotone Hermite interpolation as the native curve table.
private fun curveY(points: List<CurvePoint>, x: Float): Float {
    val i = (points.indexOfFirst { it.x >= x } - 1).coerceIn(0, points.size - 2)
    val a = points[i]
    val b = points[i + 1]
    val run = b.x - a.x
    val slope = (b.y - a.y) / run
    fun tangent(other: Float) = if (other * slope > 0f) (other + slope) / 2 else 0f
    var left = points.getOrNull(i - 1)?.let { tangent((a.y - it.y) / (a.x - it.x)) } ?: slope
    var right = points.getOrNull(i + 2)?.let { tangent((it.y - b.y) / (it.x - b.x)) } ?: slope
    val length = hypot(left, right)
    if (length > 3f * abs(slope) && length > 0f) {
        val scale = 3f * abs(slope) / length
        left *= scale
        right *= scale
    }
    val t = (x - a.x) / run
    val u = 1f - t
    return (u * u * ((1f + 2f * t) * a.y + t * run * left)
        + t * t * ((3f - 2f * t) * b.y - u * run * right)).coerceIn(0f, 1f)
}

@Composable
private fun MixerPanel(state: EditorState, workspace: WorkspaceUi, photoViewport: Container) {
    val color = workspace.layout.mixerColor
    var open by remember { mutableStateOf(false) }
    val value = state.edit.mixer[color.ordinal]
    Box {
        Action("${color.name} ▾", { open = !open }, description = "Mixer color range")
        EditorDropdown(open, { open = false }, photoViewport, Modifier) {
            for (item in MixerColor.entries) {
                EditorDropdownItem(item.name, item == color) {
                    workspace.update { copy(mixerColor = item) }
                    open = false
                }
            }
        }
    }
    fun change(value: MixerAdjustment) = state.changeEdit(state.edit.withMixer(color, value))
    key(color) {
        EditSlider("Hue", value.hue, -100f..100f, SliderFormat.Signed, state::finishEdit,
            palette = SliderPalette.hueShift(color.previewHue)) {
            change(value.copy(hue = it))
        }
        EditSlider("Saturation", value.saturation, -100f..100f, SliderFormat.Signed, state::finishEdit,
            palette = SliderPalette.saturation(color.previewHue)) {
            change(value.copy(saturation = it))
        }
        EditSlider("Luminance", value.luminance, -100f..100f, SliderFormat.Signed, state::finishEdit,
            palette = SliderPalette.tone) {
            change(value.copy(luminance = it))
        }
    }
}

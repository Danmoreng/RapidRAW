package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.delay

internal val LocalSliderValueFocus = compositionLocalOf<MutableState<FocusRequester?>?> { null }

internal enum class SliderFormat(decimals: Int, signed: Boolean = false, private val unit: String = "") {
    Number(0),
    Signed(0, signed = true),
    Percent(0, unit = "%"),
    SignedPercent(0, signed = true, unit = "%"),
    FinePercent(1, unit = "%"),
    Exposure(2, signed = true, unit = " EV"),
    Angle(1, signed = true, unit = "°"),
    Hue(0, unit = "°");

    private val specifier = "%${if (signed) "+" else ""}.${decimals}f"

    fun number(value: Float): String = String.format(Locale.ROOT, specifier, value)
    fun display(value: Float): String = number(value) + unit

    fun parse(input: String, range: ClosedFloatingPointRange<Float>): Float? {
        val value = input.trim().removeSuffix(unit.trim()).trim().replace(',', '.').toFloatOrNull()
        return value?.takeIf { it.isFinite() }?.coerceIn(range)?.let { number(it).toFloat() }
    }
}

internal object SliderPalette {
    val tone = listOf(Color(0xFF333333), Color(0xFF909090), Color(0xFFE7E7E7))
    val contrast = tone.asReversed()
    val temperature = listOf(Color(0xFF457FC7), Color(0xFF909090), Color(0xFFE59A43))
    val tint = listOf(Color(0xFF54A46B), Color(0xFF909090), Color(0xFFC574BB))
    val colorIntensity = listOf(
        Color(0xFF666666), Color(0xFF747474), Color(0xFF818181), Color(0xFF888888), Color(0xFF909090),
        Color(0xFF8A9695), Color(0xFF78AFA3), Color(0xFF79BA76), Color(0xFFD0B34F), Color(0xFFE17653),
        Color(0xFFCD4BA2), Color(0xFF6E63DE),
    )
    val hue = (0..6).map { Color.hsv((it % 6) * 60f, 0.66f, 0.82f) }

    fun hueShift(center: Float): List<Color> =
        listOf(-35f, 0f, 35f).map { Color.hsv((center + it).mod(360f), 0.66f, 0.82f) }

    fun saturation(hue: Float): List<Color> =
        listOf(Color(0xFF858585), Color.hsv(hue.mod(360f), 0.72f, 0.83f))
}

private val thumbWidth = 8.dp

private data class SliderTap(val position: Offset, val time: Long, val timeout: Long, val value: Float)

@Composable
internal fun SignedSlider(
    label: String, value: Float, onFinish: () -> Unit, palette: List<Color> = emptyList(), onChange: (Float) -> Unit,
) {
    EditSlider(label, value, -100f..100f, SliderFormat.Signed, onFinish, palette = palette, onChanged = onChange)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditSlider(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, format: SliderFormat,
    onFinished: () -> Unit, defaultValue: Float = 0f, palette: List<Color> = emptyList(),
    onChanged: (Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val span = range.endInclusive - range.start
    val tickInterval = when (format) {
        SliderFormat.Exposure -> 1f
        SliderFormat.Angle -> 5f
        SliderFormat.Hue -> 30f
        else -> if (span <= 10f) 1f else 10f
    }
    val firstTick = ceil(range.start / tickInterval).toInt()
    val lastTick = floor(range.endInclusive / tickInterval).toInt()
    val gradient = remember(palette, rtl) {
        if (palette.isEmpty()) null else Brush.horizontalGradient(if (rtl) palette.asReversed() else palette)
    }
    val slider = remember(range) { SliderState(value, valueRange = range) }
    var tap by remember(slider) { mutableStateOf<SliderTap?>(null) }
    val apply by rememberUpdatedState<(Float) -> Unit> { next ->
        if (next != slider.value) {
            onChanged(next)
            onFinished()
        }
    }
    slider.value = value.coerceIn(range)
    slider.onValueChange = {
        tap = null
        onChanged(it)
    }
    slider.onValueChangeFinished = onFinished
    LaunchedEffect(tap) {
        val single = tap ?: return@LaunchedEffect
        delay(single.timeout)
        if (tap !== single) return@LaunchedEffect
        tap = null
        apply(single.value)
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            SliderValueEditor(label, slider.value, format, range, { tap = null }, apply)
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            Slider(
                state = slider,
                modifier = Modifier.fillMaxWidth().height(22.dp).focusRequester(focus)
                    .pointerInput(slider, rtl, defaultValue) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                            focus.requestFocus()
                            val tolerance = viewConfiguration.touchSlop
                            val previous = tap
                            val doubleClick = previous != null &&
                                down.uptimeMillis - previous.time in 0L..previous.timeout &&
                                (down.position - previous.position).getDistance() <= tolerance
                            if (previous != null) {
                                tap = null
                                if (!doubleClick) apply(previous.value)
                            }

                            var moved = false
                            do {
                                val change = awaitPointerEvent(PointerEventPass.Initial).changes
                                    .firstOrNull { it.id == down.id } ?: break
                                moved = moved || slider.isDragging || change.isConsumed ||
                                    (change.position - down.position).getDistance() > tolerance
                                if (!moved && change.changedToUp() &&
                                    change.position.x in 0f..size.width.toFloat() &&
                                    change.position.y in 0f..size.height.toFloat()) {
                                    // Reserve taps for the double-click decision. Material still owns drags and keyboard input.
                                    change.consume()
                                    if (doubleClick) {
                                        apply(defaultValue.coerceIn(range))
                                    } else {
                                        val halfThumb = thumbWidth.toPx() / 2f
                                        val span = (size.width - 2f * halfThumb).coerceAtLeast(1f)
                                        val fraction = ((down.position.x - halfThumb) / span).coerceIn(0f, 1f)
                                        val next = range.start +
                                            (if (rtl) 1f - fraction else fraction) * (range.endInclusive - range.start)
                                        tap = SliderTap(down.position, change.uptimeMillis,
                                            viewConfiguration.doubleTapTimeoutMillis, next)
                                    }
                                }
                            } while (change.pressed)
                        }
                    }
                    .semantics { contentDescription = label },
                thumb = {
                    Box(Modifier.size(thumbWidth, 13.dp).clip(RoundedCornerShape(3.dp))
                        .background(colors.primary).border(1.dp, colors.surface, RoundedCornerShape(3.dp)))
                },
                track = { state ->
                    Canvas(Modifier.fillMaxWidth().height(13.dp)) {
                        val left = Offset(0f, center.y)
                        val right = Offset(size.width, center.y)
                        val trackWidth = 3.dp.toPx()
                        if (gradient != null) {
                            drawLine(gradient, left, right, trackWidth, StrokeCap.Round)
                        } else {
                            val zero = (-range.start / span).coerceIn(0f, 1f)
                            val origin = if (rtl) 1f - zero else zero
                            val fraction = if (rtl) 1f - state.coercedValueAsFraction else state.coercedValueAsFraction
                            drawLine(colors.outline, left, right, trackWidth, StrokeCap.Round)
                            drawLine(colors.primary, Offset(size.width * origin, center.y),
                                Offset(size.width * fraction, center.y), trackWidth, StrokeCap.Round)
                        }
                        for (tick in firstTick..lastTick) {
                            val fraction = (tick * tickInterval - range.start) / span
                            if (fraction <= 0f || fraction >= 1f) continue
                            val x = size.width * if (rtl) 1f - fraction else fraction
                            val centerTick = tick == 0
                            drawLine(colors.onSurfaceVariant.copy(alpha = if (centerTick) 0.85f else 0.5f),
                                Offset(x, if (centerTick) 0f else 1.5.dp.toPx()),
                                Offset(x, center.y - 2.5.dp.toPx()), strokeWidth = 1.dp.toPx())
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun SliderValueEditor(
    label: String, value: Float, format: SliderFormat, range: ClosedFloatingPointRange<Float>,
    onStart: () -> Unit, onApply: (Float) -> Unit,
) {
    var draft by remember { mutableStateOf<TextFieldValue?>(null) }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, textAlign = TextAlign.End)
    val input = draft
    if (input == null) {
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val focused by interaction.collectIsFocusedAsState()
        Text(
            format.display(value),
            Modifier.clip(shape).background(if (hovered || focused) colors.surfaceVariant else Color.Transparent)
                .hoverable(interaction).clickable(interactionSource = interaction, indication = null, role = Role.Button) {
                    onStart()
                    val number = format.number(value)
                    draft = TextFieldValue(number, TextRange(0, number.length))
                }
                .semantics { contentDescription = "Edit ${label.lowercase(Locale.ROOT)} value" }
                .padding(horizontal = 3.dp, vertical = 1.dp),
            color = colors.onSurfaceVariant, style = style, maxLines = 1,
        )
        return
    }

    val focus = remember { FocusRequester() }
    val activeInput = LocalSliderValueFocus.current
    var wasFocused by remember { mutableStateOf(false) }
    var lostFocus by remember { mutableStateOf(false) }
    fun close(commit: Boolean) {
        val text = draft?.text ?: return
        draft = null
        if (activeInput?.value === focus) activeInput.value = null
        if (commit) format.parse(text, range)?.let(onApply)
    }
    BasicTextField(
        input, { draft = it },
        Modifier.widthIn(min = 46.dp, max = 76.dp).clip(shape).background(colors.surfaceVariant)
            .border(1.dp, colors.primary, shape).padding(horizontal = 3.dp, vertical = 1.dp)
            .focusRequester(focus).shortcutTextEntry().onFocusChanged {
                if (it.isFocused) {
                    wasFocused = true
                    lostFocus = false
                    activeInput?.value = focus
                } else if (wasFocused) {
                    if (activeInput?.value === focus) activeInput.value = null
                    lostFocus = true
                }
            }.onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> close(commit = true)
                    Key.Escape -> close(commit = false)
                    else -> return@onPreviewKeyEvent false
                }
                true
            }.semantics { contentDescription = "$label value" },
        textStyle = style.copy(color = colors.onSurface), singleLine = true, cursorBrush = SolidColor(colors.primary),
    )
    LaunchedEffect(focus) { focus.requestFocus() }
    LaunchedEffect(lostFocus) {
        // Apply on a focus change while this photo's field is still mounted.
        if (lostFocus) close(commit = true)
    }
    DisposableEffect(activeInput, focus) {
        onDispose {
            if (activeInput?.value === focus) activeInput.value = null
        }
    }
}

package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Color as ComposeColor
import java.awt.Color
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import javax.swing.BorderFactory
import javax.swing.JToolTip
import javax.swing.JWindow
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal enum class EditorIcon(outline: String) {
    Gallery("M20 12 H4 M10 6 L4 12 L10 18"),
    Save("M5 3 H16 L21 8 V21 H3 V5 Z M7 3 V9 H16 V3 M7 21 V14 H17 V21"),
    Export("M9 4 H5 A1 1 0 0 0 4 5 V19 A1 1 0 0 0 5 20 H19 A1 1 0 0 0 20 19 V15 M13 4 H20 V11 M20 4 L11 13"),
    Zoom("M16 10 A6 6 0 1 1 4 10 A6 6 0 0 1 16 10 Z M14.2 14.2 L20 20"),
    Compare("M3 5 H21 V19 H3 Z M12 3 V21 M6 8 V16 M15 15 H18"),
    Grid("M4 4 H20 V20 H4 Z M9.3 4 V20 M14.7 4 V20 M4 9.3 H20 M4 14.7 H20"),
    Clipping("M4 18 L12 4 L20 18 Z M12 9 V13 M12 15.5 H12.1"),
    Pipette("M13 7 L17 11 M15 5 L18 8 M13 7 L7 13 L6 17 L10 16 L16 10 M6 18 L4 20"),
    Presets("M5 4 H19 V8 H5 Z M7 8 V20 H17 V8 M9 12 H15 M9 16 H15"),
    Crop("M6 3 V17 A1 1 0 0 0 7 18 H21 M3 6 H17 A1 1 0 0 1 18 7 V21"),
    Heal("M5 14 L14 5 A3.5 3.5 0 0 1 19 10 L10 19 A3.5 3.5 0 0 1 5 14 Z M8.5 10.5 L13.5 15.5 M10.5 8.5 L15.5 13.5"),
    Mask("M4 10 A8 8 0 0 1 7 6 M9 4 A8 8 0 0 1 14 4 M17 6 A8 8 0 0 1 20 10 M20 14 A8 8 0 0 1 17 18 M14 20 A8 8 0 0 1 9 20 M7 18 A8 8 0 0 1 4 14 M12 8 V16 M8 12 H16"),
    MaskSubject("M5 21 V18 C5 14 8 13 12 13 C16 13 19 14 19 18 V21 M12 4 A3 3 0 1 1 12 10 A3 3 0 1 1 12 4 Z"),
    MaskForeground("M3 5 H21 V19 H3 Z M4 18 L10 11 L13 15 L16 12 L21 17 M16 8 H16.1"),
    MaskBrush("M7 16 L15 6 C18 2 22 6 18 9 L10 18 M8 16 C5 14 4 17 4 19 L2 21 C6 22 10 20 10 18"),
    MaskLinear("M4 6 H20 M4 12 H20 M4 18 H12"),
    MaskRadial("M12 3 A9 9 0 1 1 12 21 A9 9 0 1 1 12 3 Z M12 8 A4 4 0 1 1 12 16 A4 4 0 1 1 12 8 Z"),
    MaskLevels("M4 20 V16 M8 20 V12 M12 20 V5 M16 20 V9 M20 20 V15"),
    MaskWhole("M4 5 H20 V19 H4 Z"),
    Eye("M3 12 C7 5 17 5 21 12 C17 19 7 19 3 12 Z M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12 Z"),
    Trash("M3 6 H21 M9 6 V3 H15 V6 M5 6 L6 21 H18 L19 6 M10 10 V17 M14 10 V17"),
    More("M5 12 H5.1 M12 12 H12.1 M19 12 H19.1"),
    Undo("M9 5 L4 10 L9 15 M4 10 H15 A5 5 0 0 1 15 20 H11"),
    Redo("M15 5 L20 10 L15 15 M20 10 H9 A5 5 0 0 0 9 20 H13"),
    History("M3 4 V9 H8 M3 9 A9 9 0 1 1 4 17 M12 7 V12 L15 14"),
    Fullscreen("M4 9 V4 H9 M15 4 H20 V9 M20 15 V20 H15 M9 20 H4 V15"),
    Star("M12 3 L14.8 8.7 L21 9.6 L16.5 14 L17.6 20.2 L12 17.3 L6.4 20.2 L7.5 14 L3 9.6 L9.2 8.7 Z"),
    Pick("M5 21 V4 C10 0 14 8 20 4 V14 C14 18 10 10 5 14"),
    Reject("M5 5 L19 19 M19 5 L5 19"),
    Filter("M3 5 H21 L14 13 V20 L10 18 V13 Z"),
    Tag("M3 5 A2 2 0 0 1 5 3 H11 L21 13 L13 21 L3 11 Z M7 7 H7.1"),
    Edits("M4 6 H20 M4 12 H20 M4 18 H20 M8 4 V8 M16 10 V14 M11 16 V20"),
    Settings("M10 2 H14 L14.7 5.1 L17 6.4 L20 5.5 L22 9 L19.7 11 V13 L22 15 L20 18.5 L17 17.6 L14.7 18.9 L14 22 H10 L9.3 18.9 L7 17.6 L4 18.5 L2 15 L4.3 13 V11 L2 9 L4 5.5 L7 6.4 L9.3 5.1 Z M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12 Z"),
    Confirm("M5 12 L10 17 L19 7"),
    Cancel("M6 6 L18 18 M18 6 L6 18"),
    RotateLeft("M4 4 V10 H10 M4 10 A8 8 0 1 1 5 17"),
    RotateRight("M20 4 V10 H14 M20 10 A8 8 0 1 0 19 17"),
    ;

    val path = PathParser().parsePathString(outline).toPath()
}

@Composable
internal fun EditorIconButton(
    icon: EditorIcon,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    selected: Boolean = false,
    primary: Boolean = false,
    value: String? = null,
    iconSize: Dp = 17.dp,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val shape = RoundedCornerShape(5.dp)
    val emphasized = primary && enabled
    val background = when {
        emphasized -> if (hovered) colors.primary.copy(alpha = 0.85f) else colors.primary
        hovered && enabled -> colors.primary.copy(alpha = 0.19f)
        selected -> colors.primary.copy(alpha = 0.11f)
        else -> colors.surfaceVariant
    }
    var anchor by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var showHint by remember { mutableStateOf(false) }
    val hintAllowed = hovered && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(hintAllowed, label) {
        showHint = false
        if (hintAllowed) {
            delay(450)
            showHint = true
        }
    }
    val sizing = if (value == null) Modifier.size(28.dp) else Modifier.height(28.dp)
    Row(
        sizing.onGloballyPositioned { anchor = it }.clip(shape).background(background)
            .border(1.dp, if (selected || focused) colors.primary else colors.outlineVariant, shape)
            .hoverable(interactions)
            .clickable(interactionSource = interactions, indication = null, enabled = enabled, role = Role.Button) {
                showHint = false
                onClick()
            }
            .semantics {
                contentDescription = label
                if (selected) this.selected = true
            }.then(if (value == null) Modifier else Modifier.padding(horizontal = 6.dp)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        val tint = (if (emphasized) colors.onPrimary else colors.onSurface).copy(alpha = if (enabled) 1f else 0.36f)
        EditorGlyph(icon, tint, Modifier.size(iconSize), filled = icon == EditorIcon.Star && selected)
        if (value != null) Text(value, color = tint, style = MaterialTheme.typography.labelMedium)
    }
    if (showHint && hintAllowed) NativeHoverTooltip(label, anchor)
}

@Composable
internal fun NativeHoverTooltip(label: String, anchor: LayoutCoordinates?) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current.density
    DisposableEffect(label, anchor, density, colors) {
        val keyboard = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val owner = keyboard.focusedWindow
        val coordinates = anchor?.takeIf { it.isAttached }
        val position = coordinates?.positionOnScreen()
        if (owner == null || coordinates == null || position == null || !position.isSpecified) {
            return@DisposableEffect onDispose {}
        }

        // An opaque nonfocusable Swing tooltip also paints above the native Vulkan canvas.
        val tooltip = JWindow(owner).apply {
            focusableWindowState = false
            isAutoRequestFocus = false
            contentPane.add(JToolTip().apply {
                tipText = label
                foreground = Color(colors.onSurface.toArgb())
                this.background = Color(colors.surfaceVariant.toArgb())
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(Color(colors.outlineVariant.toArgb())),
                    BorderFactory.createEmptyBorder(4, 7, 4, 7),
                )
            })
            pack()
            val display = owner.graphicsConfiguration
            val bounds = display.bounds
            val insets = Toolkit.getDefaultToolkit().getScreenInsets(display)
            val left = (position.x / density).roundToInt()
            val top = (position.y / density).roundToInt()
            val below = top + (coordinates.size.height / density).roundToInt() + 5
            val rightEdge = (bounds.x + bounds.width - insets.right - width).coerceAtLeast(bounds.x + insets.left)
            setLocation(
                left.coerceIn(bounds.x + insets.left, rightEdge),
                if (below + height <= bounds.y + bounds.height - insets.bottom) below else top - height - 5,
            )
            isVisible = true
        }
        onDispose { tooltip.dispose() }
    }
}

@Composable
internal fun EditorGlyph(icon: EditorIcon, tint: ComposeColor, modifier: Modifier, filled: Boolean = false) {
    Canvas(modifier) {
        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
            drawPath(icon.path, tint, style = if (filled) Fill else Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

package rapidraw.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import androidx.compose.ui.window.PopupPositionProvider
import java.awt.Color
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JDialog
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

@Composable
internal fun WindowsEditorPopup(
    photoViewport: Container,
    position: PopupPositionProvider,
    onDismiss: () -> Unit,
    focusable: Boolean = true,
    content: @Composable () -> Unit,
) {
    var anchor by remember { mutableStateOf<IntRect?>(null) }
    var canvasOrigin by remember { mutableStateOf<IntOffset?>(null) }
    Layout({}, Modifier.onGloballyPositioned { coordinates ->
        val parent = coordinates.parentLayoutCoordinates ?: return@onGloballyPositioned
        val screenPosition = parent.positionOnScreen()
        if (!screenPosition.isSpecified) return@onGloballyPositioned
        val anchorPosition = parent.positionInWindow()
        anchor = IntRect(anchorPosition.round(), parent.size)
        canvasOrigin = (screenPosition - anchorPosition).round()
    }) { _, _ -> layout(0, 0) {} }

    val bounds = anchor ?: return
    val origin = canvasOrigin ?: return
    val owner = remember(photoViewport, focusable) {
        val main = SwingUtilities.getWindowAncestor(photoViewport)
        if (focusable) KeyboardFocusManager.getCurrentKeyboardFocusManager().focusedWindow ?: main else main
    } ?: return
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val shapes = MaterialTheme.shapes
    val direction = LocalLayoutDirection.current
    val scale = LocalDensity.current.density
    val containerSize = LocalWindowInfo.current.containerSize
    val dismiss by rememberUpdatedState(onDismiss)
    val menu by rememberUpdatedState(content)
    val window = remember(owner, colors, typography, shapes, direction, focusable) {
        // An opaque owned window stays above the native Vulkan canvas and receives normal Windows mouse input.
        JDialog(owner).apply {
            isUndecorated = true
            isResizable = false
            type = Window.Type.POPUP
            focusableWindowState = focusable
            isAutoRequestFocus = focusable
            contentPane = ComposePanel().apply {
                background = Color(colors.surfaceVariant.toArgb())
                setContent {
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        MaterialTheme(colors, shapes, typography) { menu() }
                    }
                }
            }
        }
    }
    val place by rememberUpdatedState {
        val size = IntSize((window.width * scale).roundToInt(), (window.height * scale).roundToInt())
        val host = photoViewport.parent?.takeIf { !focusable && it.isShowing }
        val hostOrigin = host?.locationOnScreen?.let { IntOffset((it.x * scale).roundToInt(), (it.y * scale).roundToInt()) }
        val hostSize = host?.let { IntSize((it.width * scale).roundToInt(), (it.height * scale).roundToInt()) }
        val location = (hostOrigin ?: origin) + position.calculatePosition(bounds, hostSize ?: containerSize, direction, size)
        window.setLocation((location.x / scale).roundToInt(), (location.y / scale).roundToInt())
        if (!window.isVisible) window.isVisible = true
    }
    DisposableEffect(window) {
        val focus = object : WindowAdapter() {
            override fun windowLostFocus(event: WindowEvent) = dismiss()
        }
        val ownerGeometry = object : ComponentAdapter() {
            override fun componentMoved(event: ComponentEvent) = update()
            override fun componentResized(event: ComponentEvent) = update()

            private fun update() {
                if (focusable) dismiss() else if (owner.isShowing) place()
            }
        }
        if (focusable) window.addWindowFocusListener(focus)
        owner.addComponentListener(ownerGeometry)
        window.pack()
        onDispose {
            owner.removeComponentListener(ownerGeometry)
            window.removeWindowFocusListener(focus)
            window.dispose()
        }
    }
    SideEffect { place() }
}

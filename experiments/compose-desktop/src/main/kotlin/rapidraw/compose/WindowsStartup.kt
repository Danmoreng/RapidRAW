package rapidraw.compose

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposePanel
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import javax.swing.JFrame
import javax.swing.Timer
import kotlin.math.abs

private const val DWMWA_CLOAK = 13

internal interface DwmStartup : Library {
    fun DwmSetWindowAttribute(window: Pointer, attribute: Int, value: IntArray, size: Int): Int
    fun DwmFlush(): Int
}

internal interface Win32Startup : Library {
    fun GetClientRect(window: Pointer, rect: IntArray): Int
    fun IsZoomed(window: Pointer): Int
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun showWindowsEditor(
    window: JFrame,
    compose: ComposePanel,
    maximized: Boolean,
    layout: () -> Unit,
    trace: (String) -> Unit,
    onShown: () -> Unit,
) {
    window.addNotify()
    compose.background = window.background
    val handle = Native.getWindowPointer(window)
    val dwm = Native.load("dwmapi", DwmStartup::class.java)
    if (dwm.DwmSetWindowAttribute(handle, DWMWA_CLOAK, intArrayOf(1), Int.SIZE_BYTES) != 0) {
        System.err.println("Could not cloak the RapidRAW startup window")
        layout()
        compose.renderImmediately()
        window.isVisible = true
        trace("Window shown")
        onShown()
        return
    }

    val user = Native.load("user32", Win32Startup::class.java)
    val client = IntArray(4)
    window.isVisible = true
    val started = System.nanoTime()
    Timer(16) { event ->
        val timer = event.source as Timer
        if (!window.isDisplayable) {
            timer.stop()
            return@Timer
        }
        layout()
        val scale = compose.graphicsConfiguration.defaultTransform
        val sized = user.GetClientRect(handle, client) != 0 &&
            client[2] > 0 && client[3] > 0 &&
            abs(compose.width * scale.scaleX - client[2]) <= 2 &&
            abs(compose.height * scale.scaleY - client[3]) <= 2 &&
            (!maximized || user.IsZoomed(handle) != 0)
        if (!sized && System.nanoTime() - started < 1_000_000_000L) return@Timer
        timer.stop()
        try {
            compose.validate()
            compose.renderImmediately()
            dwm.DwmFlush()
            trace("Compose startup frame rendered at ${compose.width}×${compose.height}, client ${client[2]}×${client[3]}")
        } finally {
            if (dwm.DwmSetWindowAttribute(handle, DWMWA_CLOAK, intArrayOf(0), Int.SIZE_BYTES) != 0) {
                System.err.println("Could not reveal the prepared RapidRAW window")
            }
        }
        trace("Window shown")
        onShown()
    }.start()
}

package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.unit.dp
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.awt.BorderLayout
import java.awt.Canvas
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.Locale
import javax.swing.JFrame
import javax.swing.WindowConstants
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking

interface PreviewLibrary : Library {
    fun preview_create(window: NativeLong): Pointer?
    fun preview_draw(preview: Pointer, width: Int, height: Int, exposure: Float): Int
    fun preview_destroy(preview: Pointer)
}

private data class Frame(val width: Int, val height: Int, val exposure: Float)

fun main() {
    check(System.getenv("DISPLAY")?.isNotBlank() == true) { "An X11 display is required." }
    EventQueue.invokeLater(::openPreview)
}

private fun openPreview() {
    val frames = Channel<Frame>(Channel.CONFLATED)
    var exposure by mutableFloatStateOf(0f)
    var error by mutableStateOf<String?>(null)
    var closing = false
    val window = JFrame("RapidRAW Compose Preview")

    val canvas = object : Canvas() {
        fun requestFrame() {
            if (!isShowing || width <= 0 || height <= 0) return
            val scale = graphicsConfiguration.defaultTransform
            frames.trySend(
                Frame(
                    (width * scale.scaleX).roundToInt(),
                    (height * scale.scaleY).roundToInt(),
                    exposure,
                ),
            )
        }

        override fun paint(graphics: Graphics) = requestFrame()
        override fun update(graphics: Graphics) = requestFrame()
    }
    canvas.addComponentListener(object : ComponentAdapter() {
        override fun componentResized(event: ComponentEvent) = canvas.requestFrame()
        override fun componentShown(event: ComponentEvent) = canvas.requestFrame()
    })
    canvas.addPropertyChangeListener("graphicsConfiguration") { canvas.requestFrame() }

    val controls = ComposePanel().apply {
        preferredSize = Dimension(260, 480)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("Synthetic preview", style = MaterialTheme.typography.titleMedium)
                        Text(String.format(Locale.ROOT, "Exposure %+.1f EV", exposure))
                        Slider(
                            value = exposure,
                            valueRange = -3f..3f,
                            enabled = error == null,
                            onValueChange = {
                                exposure = it
                                canvas.requestFrame()
                            },
                        )
                        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }

    window.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    window.add(canvas, BorderLayout.CENTER)
    window.add(controls, BorderLayout.EAST)
    window.minimumSize = Dimension(600, 320)
    window.setSize(1000, 640)
    window.setLocationRelativeTo(null)
    window.addWindowListener(object : WindowAdapter() {
        override fun windowClosing(event: WindowEvent) {
            closing = true
            frames.cancel()
            if (error != null) window.dispose()
        }
    })
    window.isVisible = true

    // Capture the XID while the Canvas peer is realized. Keep it alive until the render thread
    // has destroyed the swapchain. The event thread only publishes the latest requested frame.
    val windowId = runCatching { NativeLong(Native.getComponentID(canvas)) }.getOrElse {
        error = it.message ?: "Could not obtain the X11 window handle."
        return
    }
    thread(name = "RapidRAW preview") {
        try {
            drawFrames(windowId, frames)
        } catch (failure: Exception) {
            EventQueue.invokeLater {
                if (!closing) error = failure.message ?: "The Vulkan preview failed."
            }
        } catch (failure: LinkageError) {
            EventQueue.invokeLater {
                if (!closing) error = failure.message ?: "The native preview could not be loaded."
            }
        } finally {
            EventQueue.invokeLater { if (closing) window.dispose() }
        }
    }
    canvas.requestFrame()
}

private fun drawFrames(windowId: NativeLong, frames: Channel<Frame>) {
    val path = System.getProperty("rapidraw.preview.library")
        ?: error("Set rapidraw.preview.library to the native preview library.")
    val library = Native.load(path, PreviewLibrary::class.java)
    val preview = library.preview_create(windowId) ?: error("Could not initialize the Vulkan preview. See the terminal.")
    try {
        runBlocking {
            for (frame in frames) {
                check(library.preview_draw(preview, frame.width, frame.height, frame.exposure) == 0) {
                    "Could not draw the Vulkan preview. See the terminal."
                }
            }
        }
    } finally {
        library.preview_destroy(preview)
    }
}

package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposePanel
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.event.ActionEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.KeyStroke
import javax.swing.WindowConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

fun main(args: Array<String>) {
    check(System.getenv("DISPLAY")?.isNotBlank() == true) { "An X11 display is required." }
    val pattern = args.singleOrNull() == "--test-pattern"
    val initialFolder = args.singleOrNull()?.takeUnless { pattern }?.let(Path::of)
    require(args.size <= 1) { "Pass one photo folder or --test-pattern." }
    EventQueue.invokeLater { openEditor(initialFolder, pattern) }
}

private fun openEditor(initialFolder: Path?, pattern: Boolean) {
    val window = JFrame("RapidRAW Compose Desktop")
    lateinit var state: EditorState
    val viewport = NativeViewport(
        onFailure = { state.gpuError = it },
        onClosed = { window.dispose() },
    )
    state = EditorState(viewport, pattern)
    val chooseFolder = {
        val chooser = JFileChooser(state.folder?.toFile()).apply {
            dialogTitle = "Open photo folder"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) {
            state.openFolder(chooser.selectedFile.toPath())
        }
    }

    window.contentPane = ComposePanel().apply { setContent { EditorScreen(state, viewport, chooseFolder) } }
    window.rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
        .put(KeyStroke.getKeyStroke("ctrl O"), "openFolder")
    window.rootPane.actionMap.put("openFolder", object : AbstractAction() {
        override fun actionPerformed(event: ActionEvent) = chooseFolder()
    })
    window.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    window.minimumSize = Dimension(950, 610)
    window.setSize(1360, 850)
    window.setLocationRelativeTo(null)
    window.addWindowListener(object : WindowAdapter() {
        override fun windowClosing(event: WindowEvent) {
            state.close()
            viewport.close()
        }
    })
    window.isVisible = true
    state.refreshViewport()
    initialFolder?.let(state::openFolder)
}

internal class EditorState(
    private val viewport: NativeViewport,
    testPattern: Boolean,
) {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private var folderJob: Job? = null
    private var previewJob: Job? = null
    private var folderGeneration = 0L
    private var imageGeneration = 0L
    private var closed = false

    var folder by mutableStateOf<Path?>(null)
        private set
    var photos by mutableStateOf(emptyList<Photo>())
        private set
    var selectedIndex by mutableStateOf(-1)
        private set
    val selected: Photo? get() = photos.getOrNull(selectedIndex)
    var message by mutableStateOf<String?>(null)
        private set
    var gpuError by mutableStateOf<String?>(null)
    var pixels by mutableStateOf<PreviewPixels?>(null)
        private set
    var pattern by mutableStateOf(testPattern)
        private set
    var exposure by mutableFloatStateOf(0f)
        private set
    var guides by mutableStateOf(false)
        private set
    val canAdjust: Boolean get() = gpuError == null && (pixels != null || pattern)

    fun openFolder(path: Path) {
        val generation = ++folderGeneration
        folderJob?.cancel()
        imageGeneration++
        previewJob?.cancel()
        folder = path.toAbsolutePath().normalize()
        photos = emptyList()
        selectedIndex = -1
        pattern = false
        pixels = null
        exposure = 0f
        message = "Reading folder…"
        refreshViewport()

        folderJob = io.launch {
            val result = runCatching { scanPhotos(path) }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != folderGeneration) return@invokeLater
                result.onSuccess { entries ->
                    photos = entries
                    if (entries.isEmpty()) message = "No CR3, JPEG or PNG files in this folder."
                    else select(0)
                }.onFailure { message = "Could not read the selected folder." }
            }
        }
    }

    fun select(index: Int) {
        val photo = photos.getOrNull(index) ?: return
        if (index == selectedIndex) return
        val generation = ++imageGeneration
        previewJob?.cancel()
        selectedIndex = index
        pixels = null
        exposure = 0f
        message = if (photo.raster == null) "No matching JPEG. RAW development is pending." else "Loading preview…"
        refreshViewport()

        val raster = photo.raster ?: return
        previewJob = io.launch {
            val result = runCatching { loadPreview(raster) }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != imageGeneration) return@invokeLater
                pixels = result.getOrNull()
                message = if (pixels == null) "Could not read the preview image." else null
                refreshViewport()
            }
        }
    }

    fun adjustExposure(value: Float) {
        exposure = value
        refreshViewport()
    }

    fun toggleGuides() {
        guides = !guides
        refreshViewport()
    }

    fun refreshViewport() {
        viewport.update(pixels, pattern, exposure, guides)
    }

    fun close() {
        closed = true
        io.cancel()
    }
}

package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposePanel
import java.awt.Color
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.event.ActionEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLayeredPane
import javax.swing.KeyStroke
import javax.swing.WindowConstants
import kotlin.io.path.nameWithoutExtension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

fun main(args: Array<String>) {
    check(System.getenv("DISPLAY")?.isNotBlank() == true) { "An X11 display is required." }
    // The renderers own their canvases. AWT must not paint over them during a resize.
    System.setProperty("sun.awt.noerasebackground", "true")
    // Dropdowns need their own window to appear above the native Vulkan canvas.
    System.setProperty("compose.layers.type", "WINDOW")
    val pattern = args.singleOrNull() == "--test-pattern"
    val initialFolder = args.singleOrNull()?.takeUnless { pattern }?.let(Path::of)
    require(args.size <= 1) { "Pass one photo folder or --test-pattern." }
    EventQueue.invokeLater { openEditor(initialFolder, pattern) }
}

internal enum class ExportFormat(val extension: String, val code: Int) {
    Jpeg("jpg", 0),
    Tiff("tiff", 1),
}

private fun openEditor(initialFolder: Path?, pattern: Boolean) {
    val windowBackground = Color(windowBackgroundRgb)
    val window = JFrame("RapidRAW Compose Desktop").apply {
        background = windowBackground
        rootPane.background = windowBackground
    }
    lateinit var state: EditorState
    val viewport = NativeViewport(
        onFailure = { state.gpuError = it },
        onClosed = { window.dispose() },
        onCrop = { state.updateCrop(it) },
        onViewChange = { state.changeView(it) },
    )
    state = EditorState(viewport, pattern)

    fun pickFolder(title: String): Path? {
        val chooser = JFileChooser(state.folder?.toFile()).apply {
            dialogTitle = title
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        return if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) {
            chooser.selectedFile.toPath()
        } else null
    }

    val chooseFolder = { pickFolder("Open photo folder")?.let(state::openFolder); Unit }
    val exportFolder: (ExportFormat) -> Unit = { format ->
        pickFolder("Choose export folder")?.let { state.export(it, format) }
    }
    val compose = ComposePanel().apply {
        background = windowBackground
        setContent { EditorScreen(state, viewport, chooseFolder, exportFolder) }
    }
    window.contentPane = object : JLayeredPane() {
        override fun doLayout() {
            compose.setBounds(0, 0, width, height)
        }
    }.apply {
        background = windowBackground
        isOpaque = true
        add(compose)
        // The matte stays painted in Compose behind the native window during layout.
        setLayer(viewport.component, JLayeredPane.PALETTE_LAYER)
        add(viewport.component)
    }
    val inputMap = window.rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
    fun bind(key: String, enabled: () -> Boolean = { true }, action: () -> Unit) {
        inputMap.put(KeyStroke.getKeyStroke(key), key)
        window.rootPane.actionMap.put(key, object : AbstractAction() {
            override fun isEnabled() = enabled()
            override fun actionPerformed(event: ActionEvent) = action()
        })
    }
    bind("ctrl O", action = chooseFolder)
    bind("ctrl S", action = state::save)
    bind("ctrl Z", action = state::undo)
    bind("ctrl Y", action = state::redo)
    bind("ESCAPE", { state.cropping }, state::cancelCrop)
    bind("ENTER", { state.cropping }, state::applyCrop)

    window.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    window.minimumSize = Dimension(950, 610)
    window.setSize(1360, 850)
    window.setLocationRelativeTo(null)
    window.addWindowListener(object : WindowAdapter() {
        override fun windowClosing(event: WindowEvent) {
            if (state.hasUnsavedEdits && javax.swing.JOptionPane.showConfirmDialog(
                    window, "Some photos have unsaved edits. Close without saving?",
                    "Unsaved edits", javax.swing.JOptionPane.OK_CANCEL_OPTION,
                ) != javax.swing.JOptionPane.OK_OPTION
            ) return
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
    private val raw = RawRequest()
    private val sessions = mutableMapOf<Path, EditSession>()
    private var folderJob: Job? = null
    private var previewJob: Job? = null
    private var cameraJob: Job? = null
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
    var notice by mutableStateOf<String?>(null)
        private set
    var gpuError by mutableStateOf<String?>(null)
    var pixels by mutableStateOf<PreviewImage?>(null)
        private set
    private var cameraPixels: PreviewPixels? = null
    var pattern by mutableStateOf(testPattern)
        private set
    var guides by mutableStateOf(false)
        private set
    var clipping by mutableStateOf(false)
        private set
    var viewTransform by mutableStateOf(PreviewTransform())
        private set
    var before by mutableStateOf(false)
        private set
    var camera by mutableStateOf(false)
        private set
    var cropDraft by mutableStateOf<CropDraft?>(null)
        private set
    val cropping: Boolean get() = cropDraft != null
    var session by mutableStateOf<EditSession?>(null)
        private set
    var marked by mutableStateOf(emptySet<Path>())
        private set
    var exporting by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    private var patternExposure by mutableFloatStateOf(0f)

    val canAdjust: Boolean get() = gpuError == null && (pixels != null || pattern) && !camera
    val canZoom: Boolean get() = gpuError == null && pixels != null && !cropping
    val edit: Edit get() = session?.current?.edit ?: Edit(exposure = patternExposure)
    val canSave: Boolean get() = selected != null && session?.let { it.current != it.saved } == true && !saving && !cropping
    val canExport: Boolean get() = !exporting && !cropping && (marked.isNotEmpty() || selected != null)
    val hasUnsavedEdits: Boolean get() = sessions.values.any { it.current != it.saved }
    val previewLabel: String? get() = when {
        camera -> "Camera JPEG reference"
        pixels is DevelopedRaw -> "Developed RAW"
        pixels?.mode == 4 -> "JPEG companion"
        else -> null
    }

    init {
        io.coroutineContext[Job]?.invokeOnCompletion { raw.close() }
    }

    private fun invalidateImage(): Long {
        val generation = ++imageGeneration
        raw.update(generation)
        previewJob?.cancel()
        cameraJob?.cancel()
        return generation
    }

    private fun clearImage() {
        val previous = pixels
        pixels = null
        cameraPixels = null
        camera = false
        before = false
        cropDraft = null
        viewTransform = PreviewTransform()
        session?.finish()
        session = null
        refreshViewport()
        previous?.dispose()
    }

    fun openFolder(path: Path) {
        val generation = ++folderGeneration
        folderJob?.cancel()
        invalidateImage()
        folder = path.toAbsolutePath().normalize()
        photos = emptyList()
        marked = emptySet()
        selectedIndex = -1
        pattern = false
        message = "Reading folder…"
        clearImage()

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
        val generation = invalidateImage()
        selectedIndex = index
        message = if (photo.format == PhotoFormat.Raw) "Developing RAW…" else "Loading preview…"
        clearImage()
        session = sessions[photo.path]
        val readRecipe = session == null
        previewJob = io.launch {
            val recipe = if (readRecipe) runCatching { loadRecipe(photo.path) } else null
            var developed: PreviewImage? = null
            var warning: String? = null
            try {
                ensureActive()
                developed = when (photo.format) {
                    PhotoFormat.Raw -> {
                        try {
                            raw.load(photo.path, generation)
                        } catch (failure: Exception) {
                            ensureActive()
                            val jpeg = photo.raster ?: throw failure
                            warning = "RAW development failed. Showing the JPEG companion."
                            loadPreview(jpeg).copy(mode = 4)
                        }
                    }
                    else -> loadPreview(checkNotNull(photo.raster))
                }
                ensureActive()
                val result = developed
                val status = warning
                EventQueue.invokeLater {
                    if (closed || generation != imageGeneration) {
                        result.dispose()
                        return@invokeLater
                    }
                    session = sessions.getOrPut(photo.path) { EditSession(recipe?.getOrNull() ?: Recipe()) }
                    if (recipe?.isFailure == true) notice = recipe.exceptionOrNull()?.message
                    pixels = result
                    message = status
                    refreshViewport()
                }
                developed = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EventQueue.invokeLater {
                    if (!closed && generation == imageGeneration) message = failure.message ?: "Could not read the image."
                }
            } finally {
                developed?.dispose()
            }
        }
    }

    fun changeEdit(value: Edit) {
        before = false
        val active = session
        if (active != null) active.preview(value)
        else if (pattern) patternExposure = value.exposure
        refreshViewport()
    }

    fun finishEdit() = session?.finish() ?: Unit

    fun setRawProfile(profile: RawProfile) {
        val developed = pixels as? DevelopedRaw ?: return
        val active = session ?: return
        if (!canAdjust || (profile.canon && !developed.hasCanonProfiles)) return
        active.replace(active.current.copy(edit = edit.copy(rawProfile = profile)))
        refreshViewport()
    }

    fun setLensCorrections(selected: Int) {
        val developed = pixels as? DevelopedRaw ?: return
        val active = session ?: return
        if (!canAdjust) return
        val edit = edit.copy(lensCorrections = selected and developed.lens.available)
        before = false
        active.replace(active.current.copy(edit = edit))
        refreshViewport()
    }

    fun reset() {
        if (cropping) return
        before = false
        if (pattern) patternExposure = 0f
        session?.let { it.replace(it.current.copy(edit = Edit(rawProfile = edit.rawProfile))) }
        refreshViewport()
    }

    fun undo() {
        if (cropping) return
        session?.undo()
        refreshViewport()
    }

    fun redo() {
        if (cropping) return
        session?.redo()
        refreshViewport()
    }

    fun rate(stars: Int) {
        session?.let { it.replace(it.current.copy(rating = stars)) }
    }

    fun mark(photo: Photo) {
        val path = photo.path
        marked = if (path in marked) marked.minusElement(path) else marked.plusElement(path)
    }

    fun save() {
        val photo = selected ?: return
        val active = session ?: return
        if (!canSave) return
        active.finish()
        val snapshot = active.current
        saving = true
        io.launch {
            val result = runCatching { saveRecipe(photo.path, snapshot) }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                saving = false
                result.onSuccess {
                    active.saved = snapshot
                    notice = "Edits saved."
                }.onFailure { notice = it.message ?: "Could not save edits." }
            }
        }
    }

    fun export(destination: Path, format: ExportFormat) {
        if (!canExport) return
        val paths = if (marked.isEmpty()) listOfNotNull(selected?.path) else photos.map { it.path }.filter { it in marked }
        val snapshots = paths.map { it to sessions[it]?.current?.edit }
        exporting = true
        notice = "Exporting…"
        io.launch {
            val result = runCatching {
                for ((index, item) in snapshots.withIndex()) {
                    ensureActive()
                    val (source, cached) = item
                    val effective = cached ?: loadRecipe(source).edit
                    val stem = source.nameWithoutExtension
                    var target = destination.resolve("$stem.${format.extension}")
                    var suffix = 1
                    while (Files.exists(target)) target = destination.resolve("${stem}_${suffix++}.${format.extension}")
                    checkNative(nativeImages.export_photo_v2(source.toString(), target.toString(), effective.native(), Edit.NATIVE_LENGTH.toLong(), format.code),
                        "Could not export photo ${index + 1}.")
                    EventQueue.invokeLater { if (!closed) notice = "Exported ${index + 1} / ${snapshots.size}." }
                }
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                exporting = false
                notice = result.fold({ "Exported ${snapshots.size} ${format.name.uppercase()} file(s)." },
                    { it.message ?: "Export failed." })
            }
        }
    }

    fun toggleGuides() {
        guides = !guides
        refreshViewport()
    }

    fun toggleClipping() {
        clipping = !clipping
        refreshViewport()
    }

    fun setZoom(zoom: Float) {
        changeView(PreviewTransform(zoom))
    }

    fun changeView(transform: PreviewTransform) {
        if (!canZoom || viewTransform == transform) return
        viewTransform = transform
        refreshViewport()
    }

    fun toggleBefore() {
        if (cropping) return
        before = !before
        refreshViewport()
    }

    fun toggleCamera() {
        if (cropping) return
        if (camera) {
            camera = false
            refreshViewport()
            return
        }
        cameraPixels?.let {
            showCamera()
            return
        }
        val photo = selected ?: return
        val jpeg = photo.raster ?: return
        if (photo.format != PhotoFormat.Raw || cameraJob?.isActive == true) return
        val generation = imageGeneration
        cameraJob = io.launch {
            val result = runCatching { loadPreview(jpeg).copy(mode = 5) }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != imageGeneration) return@invokeLater
                result.onSuccess {
                    cameraPixels = it
                    if (!cropping) showCamera()
                }.onFailure { notice = "Could not open camera JPEG." }
            }
        }
    }

    private fun showCamera() {
        camera = true
        viewTransform = PreviewTransform()
        refreshViewport()
    }

    fun beginCrop() {
        if (!canAdjust || session == null || cropping) return
        val edit = edit
        cropDraft = CropDraft(edit.crop, edit.angle, edit.quarterTurns)
        refreshViewport()
    }

    fun rotate(turns: Int) {
        val crop = cropDraft ?: return
        cropDraft = crop.copy(turns = (crop.turns + turns).mod(4))
        refreshViewport()
    }

    fun straighten(angle: Float) {
        val crop = cropDraft ?: return
        cropDraft = crop.copy(angle = angle)
        refreshViewport()
    }

    fun updateCrop(crop: Crop) {
        val draft = cropDraft ?: return
        if (crop == draft.crop || crop.width < 0.01f || crop.height < 0.01f) return
        cropDraft = draft.copy(crop = crop)
        refreshViewport()
    }

    fun cancelCrop() {
        if (!cropping) return
        cropDraft = null
        refreshViewport()
    }

    fun applyCrop() {
        val active = session ?: return
        val draft = cropDraft ?: return
        val updated = draft.applyTo(edit)
        if (updated != edit) {
            active.replace(active.current.copy(edit = updated))
            before = false
            viewTransform = PreviewTransform()
        }
        cropDraft = null
        refreshViewport()
    }

    fun refreshViewport() {
        val recipe = edit
        val draft = cropDraft
        val active = when {
            draft != null -> draft.applyTo(recipe)
            camera -> Edit(quarterTurns = recipe.quarterTurns)
            before -> Edit(crop = recipe.crop, angle = recipe.angle, rawProfile = recipe.rawProfile, quarterTurns = recipe.quarterTurns)
            else -> recipe
        }
        viewport.update(ViewportState(
            image = if (camera) cameraPixels else pixels,
            pattern = pattern,
            edit = active,
            guides = guides,
            clipping = clipping,
            transform = if (draft == null) viewTransform else PreviewTransform(),
            cropping = draft != null,
        ))
    }

    fun close() {
        closed = true
        invalidateImage()
        io.cancel()
        pixels?.dispose()
        pixels = null
    }
}

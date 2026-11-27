package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposePanel
import java.awt.Color
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLayeredPane
import javax.swing.KeyStroke
import javax.swing.WindowConstants
import kotlin.concurrent.thread
import kotlin.io.path.nameWithoutExtension
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.round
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
    val layout = if (pattern) WorkspaceLayout() else WorkspaceLayout.load()
    val folder = initialFolder?.toAbsolutePath()?.normalize() ?: layout.folder?.takeIf { Files.isDirectory(it) }
    EventQueue.invokeLater { openEditor(folder, layout, pattern) }
}

internal enum class ExportFormat(val extension: String, val code: Int) {
    Jpeg("jpg", 0),
    Tiff("tiff", 1),
}

private fun openEditor(initialFolder: Path?, layout: WorkspaceLayout, pattern: Boolean) {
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
        onHorizon = { line, finish -> state.updateHorizon(line, finish) },
        onFocusPhoto = { state.focusPhoto() },
        onSplitChange = { state.moveComparison(it) },
        onViewChange = { state.changeView(it) },
        onWhiteBalance = { u, v, displayed -> state.pickWhiteBalance(u, v, displayed) },
    )
    state = EditorState(viewport, pattern)
    val workspace = WorkspaceUi(layout)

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
    val exportFolder: (ExportOptions) -> Unit = { options ->
        EventQueue.invokeLater { pickFolder("Choose export folder")?.let { state.export(it, options) } }
    }
    val compose = ComposePanel().apply {
        background = windowBackground
        setContent { EditorScreen(state, viewport, workspace, chooseFolder, exportFolder) }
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
    bind("ctrl S") { if (state.libraryVisible || state.cullPhotos != null) state.saveAll() else state.save() }
    bind("ctrl G", { !state.cropping }) {
        if (state.cullPhotos != null) state.endCulling() else state.showLibrary(!state.libraryVisible)
    }
    bind("ctrl Z", action = state::undo)
    bind("ctrl Y", action = state::redo)
    bind("ESCAPE", { state.cropping || state.pickingWhiteBalance || state.comparison != Comparison.Off || state.cullPhotos != null }) {
        when {
            state.cullPhotos != null -> state.endCulling()
            state.cropping -> state.cancelCrop()
            state.pickingWhiteBalance -> state.toggleWhiteBalancePicker()
            else -> state.selectComparison(Comparison.Off)
        }
    }
    bind("ENTER", { state.cropping }, state::applyCrop)
    bind("PAGE_UP", { state.canStep(-1) }) { state.step(-1) }
    bind("PAGE_DOWN", { state.canStep(1) }) { state.step(1) }

    window.defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    val minimum = Dimension(950.coerceAtMost(screen.width), 610.coerceAtMost(screen.height))
    window.minimumSize = minimum
    var normalSize = Dimension(
        layout.windowWidth.coerceIn(minimum.width, screen.width),
        layout.windowHeight.coerceIn(minimum.height, screen.height),
    )
    window.size = normalSize
    window.setLocationRelativeTo(null)
    window.addComponentListener(object : ComponentAdapter() {
        override fun componentResized(event: ComponentEvent) {
            if (window.extendedState == Frame.NORMAL) normalSize = window.size
        }
    })
    if (layout.maximized) window.extendedState = Frame.MAXIMIZED_BOTH
    var closing = false
    window.addWindowListener(object : WindowAdapter() {
        override fun windowClosing(event: WindowEvent) {
            if (closing) return
            if (state.hasUnsavedEdits && javax.swing.JOptionPane.showConfirmDialog(
                    window, "Some photos have unsaved edits. Close without saving?",
                    "Unsaved edits", javax.swing.JOptionPane.OK_CANCEL_OPTION,
                ) != javax.swing.JOptionPane.OK_OPTION
            ) return
            closing = true
            val windowState = window.extendedState
            val size = if (windowState == Frame.NORMAL) window.size else normalSize
            val saved = workspace.layout.copy(
                windowWidth = size.width, windowHeight = size.height,
                maximized = (windowState and Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH,
                folder = state.folder, photo = state.selected?.name,
            )
            state.close()
            if (pattern) {
                viewport.close()
            } else {
                thread(name = "save-workspace-layout") {
                    runCatching { saved.save() }.onFailure {
                        System.err.println("Could not save RapidRAW workspace layout: ${it.message}")
                    }
                    EventQueue.invokeLater { viewport.close() }
                }
            }
        }
    })
    window.isVisible = true
    state.refreshViewport()
    initialFolder?.let { folder -> state.openFolder(folder, layout.photo.takeIf { folder == layout.folder }) }
}

internal class EditorState(
    private val viewport: NativeViewport,
    testPattern: Boolean,
) {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val raw = RawRequest()
    private val sessions = mutableStateMapOf<Path, EditSession>()
    private var folderJob: Job? = null
    private var previewJob: Job? = null
    private var cameraJob: Job? = null
    private var folderGeneration = 0L
    private var imageGeneration = 0L
    private var closed = false

    var folder by mutableStateOf<Path?>(null)
        private set
    var photoFocusRequest by mutableIntStateOf(0)
        private set
    private var folderPhotos by mutableStateOf(emptyList<Photo>())
    val folderPhotoCount get() = folderPhotos.size
    var minimumRating by mutableStateOf(0)
        private set
    var flagFilter by mutableStateOf(FlagFilter.All)
        private set
    var libraryVisible by mutableStateOf(false)
        private set
    private var selectionAnchor: Path? = null
    var cullPhotos by mutableStateOf<Pair<Photo, Photo>?>(null)
        private set
    private var cullImages: Pair<DevelopedRaw, DevelopedRaw>? = null
    val canCullSelection: Boolean get() = marked.size == 2 &&
        folderPhotos.count { it.path in marked && it.format == PhotoFormat.Raw } == 2
    val canZoomCull: Boolean get() = cullImages != null && gpuError == null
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
    private var cameraPixels by mutableStateOf<PreviewPixels?>(null)
    var pattern by mutableStateOf(testPattern)
        private set
    var guides by mutableStateOf(false)
        private set
    var clipping by mutableStateOf(false)
        private set
    var viewTransform by mutableStateOf(PreviewTransform())
        private set
    var comparison by mutableStateOf(Comparison.Off)
        private set
    private var splitPosition = 0.5f
    val camera: Boolean get() = comparison == Comparison.Camera && cameraPixels != null
    val cameraLoading: Boolean get() = comparison.camera && cameraPixels == null
    var cropDraft by mutableStateOf<CropDraft?>(null)
        private set
    var drawingHorizon by mutableStateOf(false)
        private set
    private var horizonLine: HorizonLine? = null
    var pickingWhiteBalance by mutableStateOf(false)
        private set
    val cropping: Boolean get() = cropDraft != null
    var session by mutableStateOf<EditSession?>(null)
        private set
    var marked by mutableStateOf(emptySet<Path>())
        private set
    private var exportRequest: ExportRequest? = null
    var exportProgress by mutableStateOf<ExportProgress?>(null)
        private set
    var exportCancelling by mutableStateOf(false)
        private set
    var exportOptions by mutableStateOf(ExportOptions())
        private set
    var saving by mutableStateOf(false)
        private set
    var applyingEdits by mutableStateOf(false)
        private set
    var copiedEdits by mutableStateOf<EditSelection?>(null)
        private set
    private var patternExposure by mutableFloatStateOf(0f)

    val canAdjust: Boolean get() = gpuError == null && (pixels != null || pattern) && !camera
    val canZoom: Boolean get() = gpuError == null && pixels != null && !cropping
    val canCompare: Boolean get() = canZoom && session != null
    val hasCameraComparison: Boolean get() = pixels is DevelopedRaw && selected?.raster != null
    val canPickWhiteBalance: Boolean get() = canAdjust && pixels is DevelopedRaw && !cropping
    val edit: Edit get() = session?.current?.edit ?: Edit(exposure = patternExposure)
    val canSave: Boolean get() = selected != null && session?.let { it.current != it.saved } == true && !saving && !cropping
    val canCopyEdits: Boolean get() = session != null && canAdjust && !cropping
    val canApplyEdits: Boolean get() = (selected != null || marked.isNotEmpty()) &&
        !applyingEdits && !cropping && cullPhotos == null
    val canSaveAll: Boolean get() = !saving && !cropping && folderPhotos.any { photo ->
        sessions[photo.path]?.let { it.current != it.saved } == true
    }
    val exportCount: Int get() = if (marked.isNotEmpty()) marked.size else if (selected != null) 1 else 0
    val exportExampleSource: Path? get() = if (marked.isEmpty()) selected?.path
        else folderPhotos.firstOrNull { it.path in marked }?.path
    val canExport: Boolean get() = exportProgress == null && !cropping && exportCount > 0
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
        comparison = Comparison.Off
        splitPosition = 0.5f
        cropDraft = null
        drawingHorizon = false
        horizonLine = null
        pickingWhiteBalance = false
        viewTransform = PreviewTransform()
        session?.finish()
        session = null
        refreshViewport()
        previous?.dispose()
    }

    fun openFolder(path: Path, preferredPhoto: String? = null) {
        if (cullPhotos != null) endCulling()
        val directory = path.toAbsolutePath().normalize()
        val generation = ++folderGeneration
        folderJob?.cancel()
        invalidateImage()
        folder = directory
        folderPhotos = emptyList()
        photos = emptyList()
        marked = emptySet()
        selectionAnchor = null
        selectedIndex = -1
        pattern = false
        message = "Reading folder…"
        clearImage()

        folderJob = io.launch {
            val result = runCatching {
                scanPhotos(directory).map { photo ->
                    ensureActive()
                    val recipe = runCatching { loadRecipe(photo.path) }.getOrNull()
                    photo.copy(storedRating = recipe?.rating ?: 0, storedFlag = recipe?.flag ?: PhotoFlag.None)
                }
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != folderGeneration) return@invokeLater
                result.onSuccess { entries ->
                    folderPhotos = entries
                    if (entries.isEmpty()) message = "No CR3, JPEG or PNG files in this folder."
                    else updateFilteredPhotos(preferredPhoto)
                }.onFailure { message = "Could not read the selected folder." }
            }
        }
    }

    fun ratingOf(photo: Photo): Int = sessions[photo.path]?.current?.rating ?: photo.storedRating

    fun flagOf(photo: Photo): PhotoFlag = sessions[photo.path]?.current?.flag ?: photo.storedFlag

    fun filterByFlag(filter: FlagFilter) {
        if (flagFilter == filter) return
        flagFilter = filter
        if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
    }

    fun showLibrary(show: Boolean) {
        if (show == libraryVisible || cropping || cullPhotos != null) return
        libraryVisible = show
        viewport.component.isVisible = !show
        if (!show && pixels == null && previewJob?.isActive != true) selected?.let(::loadSelection)
        focusPhoto()
    }

    fun selectInGrid(index: Int, extend: Boolean = false, toggle: Boolean = false) {
        val photo = photos.getOrNull(index) ?: return
        val previous = selected?.path
        val anchor = photos.indexOfFirst { it.path == (selectionAnchor ?: previous) }
        marked = when {
            extend && anchor >= 0 -> {
                val range = (minOf(anchor, index)..maxOf(anchor, index)).mapTo(linkedSetOf()) { photos[it].path }
                if (toggle) marked + range else range
            }
            toggle -> {
                val current = if (marked.isEmpty() && previous != null) setOf(previous) else marked
                if (photo.path in current) current.minusElement(photo.path) else current.plusElement(photo.path)
            }
            else -> emptySet()
        }
        if (!extend || anchor < 0) selectionAnchor = photo.path
        if (toggle && !extend && photo.path !in marked) {
            val next = photos.indexOfFirst { it.path in marked }
            if (next >= 0) {
                select(next)
            } else {
                invalidateImage()
                selectedIndex = -1
                clearImage()
                message = null
            }
        } else {
            select(index)
        }
    }

    fun selectAllInGrid() {
        marked = photos.mapTo(linkedSetOf()) { it.path }
        if (selected == null && photos.isNotEmpty()) select(0)
    }

    fun flagSelected(flag: PhotoFlag) {
        if (!canApplyEdits) return
        flagPhotos(if (marked.isEmpty()) listOfNotNull(selected?.path) else marked.toList(), flag)
    }

    fun flagPhotos(paths: List<Path>, flag: PhotoFlag) {
        if (applyingEdits || cropping || paths.isEmpty()) return
        val missing = paths.filterNot(sessions::containsKey)
        val generation = folderGeneration
        applyingEdits = true
        io.launch {
            val recipes = missing.associateWith { path ->
                ensureActive()
                runCatching { loadRecipe(path) }
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                applyingEdits = false
                if (generation != folderGeneration) return@invokeLater
                var unreadable = 0
                for (path in paths) {
                    val active = sessions[path] ?: recipes[path]?.getOrNull()?.let {
                        EditSession(it).also { created -> sessions[path] = created }
                    }
                    if (active == null) {
                        unreadable++
                        continue
                    }
                    active.replace(active.current.copy(flag = flag))
                    if (cullPhotos == null && path == selected?.path) session = active
                }
                if (cullPhotos == null && flagFilter != FlagFilter.All) updateFilteredPhotos()
                notice = if (unreadable > 0) "Could not read edits for $unreadable photos." else null
            }
        }
    }

    fun beginCulling() {
        if (!libraryVisible || !canCullSelection || cullPhotos != null) return
        val (left, right) = folderPhotos.filter { it.path in marked }
        val generation = invalidateImage()
        clearImage()
        cullPhotos = left to right
        libraryVisible = false
        message = "Developing two RAWs…"
        viewport.component.isVisible = true
        focusPhoto()
        previewJob = io.launch {
            var first: DevelopedRaw? = null
            var second: DevelopedRaw? = null
            try {
                val recipes = listOf(left, right).map { photo -> runCatching { loadRecipe(photo.path) } }
                val developedLeft = raw.load(left.path, generation).also { first = it }
                ensureActive()
                val developedRight = raw.load(right.path, generation).also { second = it }
                ensureActive()
                EventQueue.invokeLater {
                    if (closed || generation != imageGeneration) {
                        developedLeft.dispose()
                        developedRight.dispose()
                        return@invokeLater
                    }
                    listOf(left, right).zip(recipes).forEach { (photo, recipe) ->
                        recipe.onSuccess {
                            sessions.getOrPut(photo.path) { EditSession(it) }
                        }.onFailure { notice = it.message }
                    }
                    cullImages = developedLeft to developedRight
                    message = null
                    refreshViewport()
                }
                first = null
                second = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EventQueue.invokeLater {
                    if (!closed && generation == imageGeneration) {
                        message = failure.message ?: "Could not develop both RAWs."
                    }
                }
            } finally {
                first?.dispose()
                second?.dispose()
            }
        }
    }

    private fun releaseCullImages(keep: DevelopedRaw? = null) {
        cullImages?.let { (left, right) ->
            if (left !== keep) left.dispose()
            if (right !== keep) right.dispose()
        }
        cullImages = null
    }

    fun endCulling(photo: Photo? = null) {
        val (left, right) = cullPhotos ?: return
        val existingSession = photo?.let { sessions[it.path] }
        val developed = if (existingSession != null) when (photo.path) {
            left.path -> cullImages?.first
            right.path -> cullImages?.second
            else -> null
        } else null
        cullPhotos = null
        invalidateImage()
        releaseCullImages(keep = developed)
        clearImage()
        libraryVisible = true
        viewport.component.isVisible = false
        message = null
        if (photo != null) {
            if (ratingOf(photo) < minimumRating) minimumRating = 0
            if (!flagFilter.accepts(flagOf(photo))) flagFilter = FlagFilter.All
        }
        updateFilteredPhotos()
        val index = photos.indexOfFirst { it.path == photo?.path }
        if (index >= 0) {
            select(index)
            if (developed != null) {
                pixels = developed
                session = existingSession
            }
            showLibrary(false)
            refreshViewport()
        } else {
            developed?.dispose()
            focusPhoto()
        }
    }

    fun filterByRating(rating: Int) {
        if (minimumRating == rating) return
        minimumRating = rating
        if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
    }

    private fun updateFilteredPhotos(preferredPhoto: String? = null) {
        val selectedPath = selected?.path
        val priorIndex = selectedIndex
        photos = folderPhotos.filter { ratingOf(it) >= minimumRating && flagFilter.accepts(flagOf(it)) }
        selectedIndex = photos.indexOfFirst { it.path == selectedPath }
        if (selectedIndex >= 0) return
        if (photos.isNotEmpty()) {
            val remembered = photos.indexOfFirst { it.name == preferredPhoto }
            select(if (remembered >= 0) remembered else priorIndex.coerceIn(0, photos.lastIndex))
        } else {
            invalidateImage()
            message = "No photos match the filters."
            clearImage()
        }
    }

    fun canStep(delta: Int): Boolean = !cropping && cullPhotos == null &&
        selectedIndex >= 0 && selectedIndex + delta in photos.indices

    fun focusPhoto() {
        photoFocusRequest++
    }

    fun step(delta: Int) {
        if (!canStep(delta)) return
        if (libraryVisible) selectInGrid(selectedIndex + delta) else select(selectedIndex + delta)
    }

    fun select(index: Int) {
        val photo = photos.getOrNull(index) ?: return
        if (index == selectedIndex) return
        selectedIndex = index
        if (libraryVisible) {
            invalidateImage()
            clearImage()
            session = sessions[photo.path]
            message = null
        } else {
            loadSelection(photo)
        }
    }

    private fun loadSelection(photo: Photo) {
        val generation = invalidateImage()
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
        if (comparison == Comparison.Before) comparison = Comparison.Off
        val active = session
        if (active != null) active.preview(value)
        else if (pattern) patternExposure = value.exposure
        refreshViewport()
    }

    fun finishEdit() = session?.finish() ?: Unit

    fun toggleWhiteBalancePicker() {
        if (!canPickWhiteBalance) return
        pickingWhiteBalance = !pickingWhiteBalance
        if (pickingWhiteBalance) comparison = Comparison.Off
        refreshViewport()
    }

    fun pickWhiteBalance(u: Float, v: Float, displayed: Edit) {
        if (!pickingWhiteBalance || !canPickWhiteBalance) return
        val image = pixels as? DevelopedRaw ?: return
        runCatching { image.pickWhiteBalance(u, v, displayed) }.onSuccess { (temperature, tint) ->
            pickingWhiteBalance = false
            notice = null
            changeEdit(edit.copy(temperature = temperature, tint = tint))
            finishEdit()
        }.onFailure { notice = it.message ?: "Could not sample the developed RAW." }
    }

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
        if (comparison == Comparison.Before) comparison = Comparison.Off
        active.replace(active.current.copy(edit = edit))
        refreshViewport()
    }

    fun reset() {
        if (cropping) return
        if (comparison == Comparison.Before) comparison = Comparison.Off
        if (pattern) patternExposure = 0f
        session?.let { it.replace(it.current.copy(edit = Edit(rawProfile = edit.rawProfile))) }
        refreshViewport()
    }

    fun undo() {
        if (cropping) return
        val before = session?.current
        session?.undo()
        updateAfterRecipeChange(before)
        refreshViewport()
    }

    fun redo() {
        if (cropping) return
        val before = session?.current
        session?.redo()
        updateAfterRecipeChange(before)
        refreshViewport()
    }

    private fun updateAfterRecipeChange(before: Recipe?) {
        val after = session?.current
        if ((minimumRating > 0 && before?.rating != after?.rating) ||
            (flagFilter != FlagFilter.All && before?.flag != after?.flag)
        ) updateFilteredPhotos()
    }

    fun rate(stars: Int) {
        session?.let { it.replace(it.current.copy(rating = stars)) }
        if (minimumRating > 0) updateFilteredPhotos()
    }

    fun mark(photo: Photo) {
        val path = photo.path
        marked = if (path in marked) marked.minusElement(path) else marked.plusElement(path)
    }

    fun save() {
        val photo = selected ?: return
        val active = session ?: return
        if (!canSave) return
        saveSessions(listOf(photo.path to active))
    }

    fun saveAll() {
        if (!canSaveAll) return
        val changed = folderPhotos.mapNotNull { photo ->
            sessions[photo.path]?.takeIf { it.current != it.saved }?.let { photo.path to it }
        }
        saveSessions(changed)
    }

    private fun saveSessions(targets: List<Pair<Path, EditSession>>) {
        val snapshots = targets.map { (path, active) ->
            active.finish()
            Triple(path, active, active.current)
        }
        saving = true
        io.launch {
            val results = snapshots.map { (path, active, recipe) ->
                ensureActive()
                Triple(active, recipe, runCatching { saveRecipe(path, recipe) }.exceptionOrNull()?.let {
                    "${path.fileName} — ${it.message ?: "Could not save edits."}"
                })
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                saving = false
                results.forEach { (active, recipe, error) ->
                    if (error == null) active.saved = recipe
                }
                val problems = results.mapNotNull { it.third }
                notice = when {
                    problems.isNotEmpty() -> "Saved ${results.size - problems.size} / ${results.size} photos. ${problems.first()}"
                    results.size == 1 -> "Edits saved."
                    else -> "Edits saved for ${results.size} photos."
                }
            }
        }
    }

    fun copyEdits(selection: EditSelection) {
        copiedEdits = selection
        notice = "Edits copied."
    }

    fun applyEdits(selection: EditSelection, toMarked: Boolean) {
        if (!canApplyEdits || selection.groups.isEmpty()) return
        val targets = if (toMarked) folderPhotos.filter { it.path in marked } else listOfNotNull(selected)
        if (targets.isEmpty()) return
        val generation = folderGeneration
        applyingEdits = true
        notice = null
        io.launch {
            val recipes = runCatching {
                targets.associateWith { photo ->
                    ensureActive()
                    try {
                        check(Files.isRegularFile(photo.path)) { "Photo file is missing." }
                        loadRecipe(photo.path)
                    } catch (failure: Exception) {
                        throw IllegalStateException("${photo.name} — ${failure.message ?: "Could not read edits."}", failure)
                    }
                }
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                applyingEdits = false
                if (generation != folderGeneration) return@invokeLater
                recipes.onSuccess { loaded ->
                    var changed = 0
                    for ((photo, diskRecipe) in loaded) {
                        // Selection and edits can change while the recipes are read.
                        val active = sessions.getOrPut(photo.path) { EditSession(diskRecipe) }
                        val current = active.current
                        val next = selection.applyTo(current.edit, raw = photo.format == PhotoFormat.Raw)
                        if (next == current.edit) continue
                        active.replace(current.copy(edit = next))
                        changed++
                        if (photo.path == selected?.path) {
                            session = active
                            if (AdjustmentGroup.Geometry in selection.groups) viewTransform = PreviewTransform()
                            if (comparison == Comparison.Before) comparison = Comparison.Off
                        }
                    }
                    if (changed > 0) refreshViewport()
                    notice = when (changed) {
                        0 -> "The target photos already have these settings."
                        1 -> "Applied edits to 1 photo."
                        else -> "Applied edits to $changed photos."
                    }
                }.onFailure { notice = it.message ?: "Could not apply edits." }
            }
        }
    }

    fun export(destination: Path, options: ExportOptions) {
        if (!canExport) return
        val template = ExportNameTemplate.parse(options.filenameTemplate) ?: return
        val paths = if (marked.isEmpty()) listOfNotNull(selected?.path) else folderPhotos.map { it.path }.filter { it in marked }
        val snapshots = paths.map { it to sessions[it]?.current?.edit }
        val request = ExportRequest()
        exportRequest = request
        exportOptions = options
        exportProgress = ExportProgress(0, snapshots.size)
        exportCancelling = false
        notice = null
        var completed = 0
        var failure: Throwable? = null
        io.launch {
            failure = runCatching {
                require(Files.isDirectory(destination)) { "Choose an existing export folder." }
                for ((index, entry) in snapshots.withIndex()) {
                    val (source, cached) = entry
                    ensureActive()
                    if (request.cancelled) break
                    val progress = ExportProgress(completed, snapshots.size, source.fileName.toString())
                    EventQueue.invokeLater { if (!closed && exportRequest === request) exportProgress = progress }
                    val effective = cached ?: loadRecipe(source).edit
                    val time = if (template.needsCaptureTime) exportCaptureTime(source) else null
                    val stem = template.stem(source.nameWithoutExtension, index + 1, snapshots.size, time)
                    val format = options.format
                    var target = destination.resolve("$stem.${format.extension}")
                    var suffix = 1
                    while (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) target = destination.resolve("${stem}_${suffix++}.${format.extension}")
                    request.write(source, target, effective, options)
                    completed++
                }
            }.exceptionOrNull()
        }.invokeOnCompletion { cause ->
            EventQueue.invokeLater {
                request.close()
                if (closed) return@invokeLater
                exportRequest = null
                exportProgress = null
                exportCancelling = false
                notice = when {
                    completed == snapshots.size -> "Exported $completed ${options.format.name.uppercase()} file(s)."
                    request.cancelled -> "Export cancelled after $completed / ${snapshots.size} photos."
                    else -> (failure ?: cause)?.message ?: "Export failed after $completed / ${snapshots.size} photos."
                }
            }
        }
    }

    fun cancelExport() {
        val request = exportRequest ?: return
        exportCancelling = true
        request.cancel()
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
        if ((!canZoom && !canZoomCull) || viewTransform == transform) return
        viewTransform = transform
        refreshViewport()
    }

    fun selectComparison(view: Comparison) {
        if (!canCompare || (view.camera && !hasCameraComparison) || comparison == view) return
        comparison = view
        pickingWhiteBalance = false
        refreshViewport()
        if (!view.camera || cameraPixels != null || cameraJob?.isActive == true) return
        val jpeg = selected?.raster ?: return
        val generation = imageGeneration
        cameraJob = io.launch {
            val result = runCatching { loadPreview(jpeg) }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != imageGeneration) return@invokeLater
                result.onSuccess {
                    cameraPixels = it
                }.onFailure {
                    if (comparison.camera) comparison = Comparison.Off
                    notice = "Could not open camera JPEG."
                }
                refreshViewport()
            }
        }
    }

    fun moveComparison(position: Float) {
        if (!comparison.split || cameraLoading || position == splitPosition) return
        splitPosition = position
        refreshViewport()
    }

    fun beginCrop() {
        if (!canAdjust || session == null || cropping || applyingEdits) return
        pickingWhiteBalance = false
        comparison = Comparison.Off
        val edit = edit
        cropDraft = CropDraft(edit.crop, edit.angle, edit.quarterTurns, edit.cropAspect)
        refreshViewport()
    }

    fun rotate(turns: Int) {
        val crop = cropDraft ?: return
        cropDraft = crop.copy(turns = (crop.turns + turns).mod(4))
        refreshViewport()
    }

    private fun imageAspect(turns: Int = 0): Float? {
        val image = pixels ?: return null
        val ratio = image.sourceWidth.toFloat() / image.sourceHeight
        return if (turns % 2 == 0) ratio else 1f / ratio
    }

    fun changeCropAspect(aspect: CropAspect) {
        val draft = cropDraft ?: return
        val ratio = aspect.normalized(imageAspect(draft.turns) ?: return)
        if (ratio != null && ratio !in 0.012f..(1f / 0.012f)) {
            notice = "That aspect would make the crop too narrow for this photo."
            return
        }
        val bounded = if (ratio != null) {
            draft.crop.oriented(draft.turns).withAspect(ratio).unrotated(draft.turns)
        } else draft.crop
        cropDraft = draft.copy(crop = bounded, aspect = aspect.oriented(draft.turns))
        refreshViewport()
    }

    fun toggleHorizon() {
        if (!cropping) return
        drawingHorizon = !drawingHorizon
        horizonLine = null
        refreshViewport()
    }

    fun updateHorizon(line: HorizonLine?, finish: Boolean) {
        val draft = cropDraft ?: return
        if (!drawingHorizon) return
        if (finish && line != null) {
            val ratio = imageAspect(draft.turns) ?: return
            val dx = (line.x2 - line.x1) * ratio
            val dy = line.y2 - line.y1
            val direction = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
            // The same line points either way, and a vertical edge can also level the frame.
            val offAxis = direction - round(direction / 90f) * 90f
            if (abs(offAxis) > 0.01f) {
                val angle = (draft.angle - offAxis).coerceIn(-maximumStraightenAngle, maximumStraightenAngle)
                val crop = draft.crop.insideStraightenedPhoto(angle, imageAspect() ?: return)
                cropDraft = draft.copy(crop = crop, angle = angle)
            }
            drawingHorizon = false
            horizonLine = null
        } else {
            horizonLine = line
        }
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
        drawingHorizon = false
        horizonLine = null
        refreshViewport()
    }

    fun applyCrop() {
        val active = session ?: return
        val draft = cropDraft ?: return
        val updated = draft.applyTo(edit)
        if (updated != edit) {
            active.replace(active.current.copy(edit = updated))
            viewTransform = PreviewTransform()
        }
        cropDraft = null
        drawingHorizon = false
        horizonLine = null
        refreshViewport()
    }

    fun refreshViewport() {
        cullPhotos?.let { (left, right) ->
            val pair = cullImages
            viewport.update(if (pair != null) {
                ViewportState(
                    image = pair.first, edit = sessions[left.path]?.current?.edit ?: Edit(),
                    transform = viewTransform,
                    secondary = CullPreview(pair.second, sessions[right.path]?.current?.edit ?: Edit()),
                )
            } else ViewportState())
            return
        }
        val recipe = edit
        val draft = cropDraft
        val active = if (draft == null) recipe else draft.applyTo(recipe)
        val shownComparison = comparison.takeUnless { cameraLoading || draft != null } ?: Comparison.Off
        viewport.update(ViewportState(
            image = pixels,
            pattern = pattern,
            edit = active,
            guides = guides,
            clipping = clipping,
            transform = if (draft == null) viewTransform else PreviewTransform(),
            cropping = draft != null,
            cropRatio = draft?.let {
                val ratio = imageAspect(it.turns) ?: return@let null
                it.aspect.oriented(it.turns).normalized(ratio)
            },
            drawingHorizon = drawingHorizon,
            horizon = horizonLine,
            pickingWhiteBalance = pickingWhiteBalance,
            comparison = shownComparison,
            camera = cameraPixels,
            splitPosition = splitPosition,
        ))
    }

    fun close() {
        closed = true
        exportRequest?.cancel()
        invalidateImage()
        io.cancel()
        releaseCullImages()
        pixels?.dispose()
        pixels = null
    }
}

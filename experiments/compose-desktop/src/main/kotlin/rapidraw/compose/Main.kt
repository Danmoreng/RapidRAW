package rapidraw.compose

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.graphics.ImageBitmap
import com.sun.jna.Native
import com.sun.jna.Platform
import java.awt.Color
import java.awt.Desktop
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Graphics
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLayeredPane
import javax.swing.KeyStroke
import javax.swing.Timer
import javax.swing.WindowConstants
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.round
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

fun main(args: Array<String>) {
    val startedAt = System.nanoTime()
    val diagnostics = System.getenv("RAPIDRAW_VULKAN_DIAGNOSTICS") == "1"
    val startupTrace: (String) -> Unit = { step ->
        if (diagnostics) System.err.println("RapidRAW startup +${(System.nanoTime() - startedAt) / 1_000_000} ms: $step")
    }
    if (!Platform.isWindows()) {
        check(System.getenv("DISPLAY")?.isNotBlank() == true) { "An X11 display is required on Linux." }
    }
    // The renderers own their canvases. AWT must not paint over them during a resize.
    System.setProperty("sun.awt.noerasebackground", "true")
    // Windows hosts the editor's dropdowns and dialogs separately. Keep small text menus on their own Compose canvas.
    if (!Platform.isWindows()) System.setProperty("compose.layers.type", "WINDOW")
    val pattern = args.singleOrNull() == "--test-pattern"
    val initialFolder = args.singleOrNull()?.takeUnless { pattern }?.let(Path::of)
    require(args.size <= 1) { "Pass one photo folder or --test-pattern." }
    val saved = if (pattern) WorkspaceLayout() else WorkspaceLayout.load()
    val layout = initialFolder?.let(saved::withSource) ?: saved
    val folder = initialFolder?.toAbsolutePath()?.normalize() ?: layout.folder?.takeIf { Files.isDirectory(it) }
    val defaults = if (pattern) CameraDefaults(CameraDefaultSettings()) else runCatching {
        CameraDefaults(CameraDefaultsStore.load())
    }.getOrElse { problem ->
        System.err.println("Could not load camera defaults: ${problem.message}")
        CameraDefaults(CameraDefaultSettings())
    }
    startupTrace("Workspace preferences read")
    EventQueue.invokeLater { openEditor(folder, layout, pattern, defaults, startupTrace) }
}

internal enum class ExportFormat(val label: String, val extension: String, val code: Int) {
    Jpeg("JPEG", "jpg", 0),
    Tiff("16-bit TIFF", "tiff", 1),
    Png("16-bit PNG", "png", 2),
    HdrPng("HDR PNG (PQ)", "png", 3);

    fun acceptsExtension(suffix: String): Boolean = when (this) {
        Jpeg -> suffix.equals("jpg", true) || suffix.equals("jpeg", true)
        Tiff -> suffix.equals("tiff", true) || suffix.equals("tif", true)
        Png, HdrPng -> suffix.equals("png", true)
    }
}

private fun enterPhotoFullscreen(window: JFrame): () -> Unit {
    if (Platform.isWindows()) {
        // Keep the same HWND and desktop display mode across the transition.
        val saved = nativeImages.photo_fullscreen_enter(Native.getWindowPointer(window))
            ?: error(nativeImages.image_error() ?: "Could not open the fullscreen photo.")
        return { checkNative(nativeImages.photo_fullscreen_exit(saved), "Could not restore the photo window.") }
    }
    val device = window.graphicsConfiguration.device
    val bounds = window.bounds
    val extendedState = window.extendedState
    device.fullScreenWindow = window
    return {
        device.fullScreenWindow = null
        if (extendedState == Frame.NORMAL) window.bounds = bounds
        window.extendedState = extendedState
    }
}

private fun openEditor(
    initialFolder: Path?, layout: WorkspaceLayout, pattern: Boolean, defaults: CameraDefaults,
    startupTrace: (String) -> Unit,
) {
    val windows = Platform.isWindows()
    val windowBackground = Color(windowBackgroundRgb)
    val window = JFrame("RapidRAW Compose").apply {
        background = windowBackground
        rootPane.background = windowBackground
        iconImages = listOf("32x32.png", "64x64.png", "icon.png").map { name ->
            checkNotNull(EditorState::class.java.getResourceAsStream("/rapidraw/icons/$name")).use(ImageIO::read)
        }
    }
    lateinit var state: EditorState
    lateinit var toggleFullscreen: () -> Unit
    val viewport = NativeViewport(
        onFailure = { state.gpuError = it },
        onClosed = { window.dispose() },
        onCrop = { state.updateCrop(it) },
        onApplyCrop = { state.applyCrop() },
        onHorizon = { line, finish -> state.updateHorizon(line, finish) },
        onPerspectiveLine = { line, finish -> state.updatePerspectiveLine(line, finish) },
        onFocusPhoto = { state.focusPhoto() },
        onExitPhotoFullscreen = { toggleFullscreen() },
        onFocusCull = { state.focusCull(it) },
        onSplitChange = { state.moveComparison(it) },
        onViewChange = { state.changeView(it) },
        onWhiteBalance = { u, v, displayed -> state.pickWhiteBalance(u, v, displayed) },
        onHealingStroke = { points, radius, displayed -> state.paintHealingStroke(points, radius, displayed) },
        onMaskStroke = { points, displayed -> state.paintMask(points, displayed) },
        onHealingFailure = { state.showNotice(it) },
        prepareContextMenu = { state.preparePreviewContext() },
        startupTrace = startupTrace,
    )
    state = EditorState(viewport, pattern, defaults)
    val workspace = WorkspaceUi(layout)
    val exportUi = ExportUi(workspace)
    val photoContext = PhotoContextUi(state, exportUi, workspace::revealLibrary)
    val shortcutFocus = ShortcutFocus()
    var restoreFullscreen: (() -> Unit)? = null
    fun layoutWindow() {
        if (!window.isDisplayable) return
        window.invalidate()
        window.validate()
        window.rootPane.doLayout()
        window.contentPane.doLayout()
        window.repaint()
    }
    toggleFullscreen = {
        val restore = restoreFullscreen
        if (restore != null) {
            val result = runCatching(restore)
            restoreFullscreen = null
            state.showPhotoFullscreen(false)
            layoutWindow()
            EventQueue.invokeLater(::layoutWindow)
            result.onFailure { state.showNotice(it.message ?: "Could not restore the photo window.") }
        } else if (state.canShowPhotoFullscreen) {
            state.showPhotoFullscreen(true)
            runCatching { enterPhotoFullscreen(window) }
                .onSuccess { restoreFullscreen = it }
                .onFailure {
                    state.showPhotoFullscreen(false)
                    state.showNotice(it.message ?: "Could not open the fullscreen photo.")
                }
            layoutWindow()
        }
    }

    val dialogs = SystemDialogs(window, state::showNotice)
    val chooseFolder = {
        dialogs.chooseFolder("Open photo folder", state.folder, "_Open") { folder ->
            workspace.addSource(folder)
            state.openFolder(folder)
        }
    }
    val chooseLut = {
        val target = state.selected?.id
        if (target != null) dialogs.chooseLut(state.folder) { state.importLut(target, it) }
    }
    val chooseCatalogueDirectory: (String) -> Unit = { name ->
        dialogs.chooseFolder("Choose where to create $name", state.activeCatalogueDirectory?.parent, "_Choose") {
            state.createNamedCatalogue(name, it)
        }
    }
    val chooseExportDestination: (List<Photo>, ExportOptions) -> Unit = { photos, options ->
        EventQueue.invokeLater {
            val initial = state.lastExportDirectory ?: photos.firstOrNull()?.path?.parent ?: state.folder
            val photo = photos.singleOrNull()
            if (photo == null) {
                dialogs.chooseFolder("Choose export folder", initial, "_Choose") { state.exportTo(it, options, photos) }
            } else {
                val naming = checkNotNull(ExportNameTemplate.parse(ExportNameTemplate.DEFAULT))
                val stem = naming.stem(photo.id.exportStem, 1, 1, null)
                val format = options.format
                dialogs.savePhoto(initial, "$stem.${format.extension}", format.extension) { selected ->
                    val name = selected.fileName.toString()
                    val target = if (format.acceptsExtension(name.substringAfterLast('.', ""))) selected
                        else selected.resolveSibling("$name.${format.extension}")
                    state.exportTo(target, options, photos, saveFile = true)
                }
            }
        }
    }
    val relinkCatalog: (CatalogRoot) -> Unit = { root ->
        dialogs.chooseFolder("Relink ${root.label}", root.path?.parent ?: state.folder?.parent, "_Relink") { path ->
            state.relinkCatalog(root, path, workspace::addSource)
        }
    }
    val backupCatalog = {
        dialogs.chooseFolder("Choose where to save the catalogue backup", state.folder?.parent, "_Choose") { parent ->
            state.backupCatalog(parent)
        }
    }
    val restoreCatalog = {
        dialogs.chooseFolder("Choose the catalogue backup", state.folder?.parent, "_Open") { source ->
            EventQueue.invokeLater {
                dialogs.chooseFolder("Choose where to restore the catalogue", source.parent, "_Choose") { parent ->
                    state.restoreCatalog(source, parent)
                }
            }
        }
    }
    val chooseModel = {
        dialogs.chooseFolder("Choose EmbeddingGemma 2 model files", state.semantic.modelDirectory, "_Choose") { directory ->
            state.semantic.configure(directory)
        }
    }
    val firstComposeFrame = AtomicBoolean(false)
    val compose = ComposePanel().apply {
        background = windowBackground
        setContent {
            PlatformAlertDialogs {
                CompositionLocalProvider(LocalPhotoContext provides photoContext, LocalShortcutFocus provides shortcutFocus) {
                    EditorScreen(state, viewport, workspace, exportUi, chooseFolder, chooseLut, chooseExportDestination, relinkCatalog,
                        backupCatalog, restoreCatalog, chooseCatalogueDirectory, chooseModel, toggleFullscreen,
                        onFrameDrawn = {
                            if (firstComposeFrame.compareAndSet(false, true)) {
                                startupTrace("First Compose frame recorded")
                            }
                        })
                }
            }
        }
    }
    window.contentPane = object : JLayeredPane() {
        override fun paintComponent(graphics: Graphics) {
            if (windows) {
                graphics.color = background
                graphics.fillRect(0, 0, width, height)
            } else {
                super.paintComponent(graphics)
            }
        }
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
    fun bind(key: KeyStroke, enabled: () -> Boolean = { true }, action: () -> Unit) {
        inputMap.put(key, key)
        window.rootPane.actionMap.put(key, object : AbstractAction() {
            override fun isEnabled() = enabled()
            override fun actionPerformed(event: ActionEvent) = action()
        })
    }
    fun bind(shortcut: EditorShortcut, enabled: () -> Boolean = { true }, action: () -> Unit) {
        shortcut.keys.forEach { bind(it, enabled, action) }
    }
    val editorOrGallery = { !state.settingsVisible && !state.photoFullscreen && !state.reviewingSeries }
    val ready = { !shortcutFocus.editingText && !dialogs.active && editorOrGallery() && !photoContext.confirmingRemoval }
    val editingPhoto = { ready() && !state.libraryVisible && state.cullPhotos == null }
    val matchingPhotos = { ready() && state.canModifyPhotos(state.shortcutPhotos()) }
    val zooming = { ready() && !state.libraryVisible && (state.canZoom || state.canZoomCull) }
    bind(EditorShortcuts.OpenFolder, { !dialogs.active && !state.catalogImporting && editorOrGallery() }, chooseFolder)
    bind(EditorShortcuts.Save) { if (state.libraryVisible || state.cullPhotos != null) state.saveAll() else state.save() }
    bind(EditorShortcuts.ToggleGallery, { !dialogs.active && !state.cropping && editorOrGallery() }) {
        if (state.cullPhotos != null) state.endCulling() else state.showLibrary(!state.libraryVisible)
    }
    bind(EditorShortcuts.OpenPhoto, { ready() && (state.cropping || state.libraryVisible && !state.catalogImporting) }) {
        if (state.cropping) state.applyCrop() else state.openActiveGalleryPhoto()
    }
    bind(EditorShortcuts.SelectAll, { ready() && state.libraryVisible && !state.semantic.visible }) {
        if (state.usesCatalogueResults) state.catalogue.selectAllLoaded() else state.selectAllInGrid()
    }
    bind(EditorShortcuts.CopyPath, { ready() && state.activeShortcutPhoto() != null }) {
        state.activeShortcutPhoto()?.let { photo ->
            runCatching {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(photo.path.toString()), null)
            }.onFailure { state.showNotice("Could not copy the photo path.") }
        }
    }
    bind(EditorShortcuts.Settings, { !dialogs.active && !shortcutFocus.editingText && editorOrGallery() }) {
        state.showSettings(true)
    }
    bind(EditorShortcuts.PreviousPhoto, { editingPhoto() && state.canStep(-1) }) { state.step(-1) }
    bind(EditorShortcuts.NextPhoto, { editingPhoto() && state.canStep(1) }) { state.step(1) }
    bind(EditorShortcuts.Undo, ready, state::undo)
    bind(EditorShortcuts.Redo, ready, state::redo)
    bind(EditorShortcuts.Copy, { ready() && state.activeShortcutPhoto()?.editable == true && state.canChangePhotoEdits }) {
        state.activeShortcutPhoto()?.let(photoContext::copy)
    }
    bind(EditorShortcuts.Paste, { matchingPhotos() && state.copiedEdits != null }) { photoContext.paste(state.shortcutPhotos()) }
    bind(EditorShortcuts.RotateLeft, { editingPhoto() && state.canAdjust }) { state.rotateFromShortcut(-1) }
    bind(EditorShortcuts.RotateRight, { editingPhoto() && state.canAdjust }) { state.rotateFromShortcut(1) }
    bind(EditorShortcuts.Before, { editingPhoto() && state.canCompare }, state::toggleBeforeAfter)
    bind(EditorShortcuts.Fit, zooming) { state.setZoom(0f) }
    bind(EditorShortcuts.Zoom100, zooming) { state.setZoom(1f) }
    bind(EditorShortcuts.ZoomIn, { zooming() && !state.cropping }) { viewport.stepCenteredZoom(true) }
    bind(EditorShortcuts.ZoomOut, { zooming() && !state.cropping }) { viewport.stepCenteredZoom(false) }
    bind(EditorShortcuts.CycleZoom, zooming) { state.setZoom(if (state.viewTransform.zoom == 0f) 1f else 0f) }
    bind(EditorShortcuts.Fullscreen, { !shortcutFocus.editingText && !dialogs.active &&
        (state.photoFullscreen || state.canShowPhotoFullscreen) }, toggleFullscreen)
    EditorShortcuts.Rating.forEachIndexed { rating, shortcut ->
        bind(shortcut, matchingPhotos) {
            if (!state.libraryVisible && state.session != null) state.rate(rating, workspace.layout.advanceAfterRating)
            else state.ratePhotos(state.shortcutPhotos().map(Photo::id), rating)
        }
    }
    fun changeFlag(flag: PhotoFlag) {
        val photos = state.shortcutPhotos()
        val value = if (photos.all { state.flagOf(it) == flag }) PhotoFlag.None else flag
        state.flagPhotos(photos.map(Photo::id), value)
    }
    bind(EditorShortcuts.Pick, matchingPhotos) { changeFlag(PhotoFlag.Pick) }
    bind(EditorShortcuts.Reject, matchingPhotos) { changeFlag(PhotoFlag.Reject) }
    bind(EditorShortcuts.Unflag, matchingPhotos) { changeFlag(PhotoFlag.None) }
    bind(EditorShortcuts.Trash, ready) { photoContext.trash() }
    EditorShortcuts.ColorLabels.forEachIndexed { index, shortcut ->
        bind(shortcut, matchingPhotos) {
            state.labelPhotos(state.shortcutPhotos().map(Photo::id), PhotoColorLabel.entries[index])
        }
    }
    val sourcesVisible = { ready() && state.cullPhotos == null && !state.pattern }
    bind(EditorShortcuts.Sources, sourcesVisible) {
        photoContext.dismiss()
        val alreadyOpen = workspace.layout.libraryPage == LibraryPage.Sources &&
            (state.libraryVisible || DockPanel.Library !in workspace.layout.hiddenDocks)
        workspace.revealLibrary()
        exportUi.selectPage(LibraryPage.Sources)
        workspace.update { copy(catalogueTreeOpen = !alreadyOpen || !catalogueTreeOpen) }
    }
    bind(EditorShortcuts.Info, sourcesVisible) {
        photoContext.dismiss()
        workspace.revealLibrary()
        exportUi.selectPage(if (workspace.layout.libraryPage == LibraryPage.Info) LibraryPage.Sources else LibraryPage.Info)
    }
    bind(EditorShortcuts.Exif, sourcesVisible) {
        photoContext.dismiss()
        val alreadyOpen = workspace.layout.libraryPage == LibraryPage.Info
        workspace.revealLibrary()
        exportUi.selectPage(LibraryPage.Info)
        workspace.showExif = !alreadyOpen || !workspace.showExif
    }
    bind(EditorShortcuts.Export, { ready() && state.canExport }) {
        photoContext.dismiss()
        exportUi.open()
    }
    bind(EditorShortcuts.Crop, { editingPhoto() && state.canAdjust }) {
        if (state.cropping) state.cancelCrop() else state.beginCrop()
    }
    bind(EditorShortcuts.Masks, { editingPhoto() && state.canMask }) { workspace.showMasks() }
    bind(EditorShortcuts.Presets, { editingPhoto() && (state.canPreviewPreset || workspace.browsePresets) }) {
        workspace.togglePresets()
    }
    bind(EditorShortcuts.Filmstrip, editingPhoto) { workspace.toggleDock(DockPanel.Filmstrip) }
    bind(EditorShortcuts.LibraryDock, editingPhoto) { workspace.toggleDock(DockPanel.Library) }
    bind(EditorShortcuts.AdjustmentsDock, editingPhoto) { workspace.toggleDock(DockPanel.Adjustments) }
    bind(KeyStroke.getKeyStroke("ESCAPE"), {
        photoContext.sidebarRequest != null || workspace.browsePresets || workspace.layout.libraryPage == LibraryPage.Export || state.cropping || state.healingBrush ||
            state.pickingWhiteBalance || state.comparison != Comparison.Off || state.cullPhotos != null ||
            state.photoFullscreen || state.settingsVisible || state.reviewingSeries ||
            (!state.libraryVisible && !state.pattern && state.folder != null)
    }) {
        when {
            state.photoFullscreen -> toggleFullscreen()
            state.settingsVisible -> state.showSettings(false)
            state.reviewingSeries -> state.endSeries()
            photoContext.sidebarRequest != null -> photoContext.dismiss()
            workspace.browsePresets -> workspace.closePresets()
            workspace.layout.libraryPage == LibraryPage.Export -> exportUi.close()
            state.cullPhotos != null -> state.endCulling()
            state.cropping -> state.cancelCrop()
            state.healingBrush -> state.finishHealing()
            state.pickingWhiteBalance -> state.toggleWhiteBalancePicker()
            state.comparison != Comparison.Off -> state.selectComparison(Comparison.Off)
            else -> state.showLibrary(true)
        }
    }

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
            if (!state.photoFullscreen && window.extendedState == Frame.NORMAL) normalSize = window.size
        }
    })
    if (layout.maximized) window.extendedState = Frame.MAXIMIZED_BOTH
    var closing = false
    var flushing = false
    fun closeEditor() {
        if (closing) return
        closing = true
        if (state.photoFullscreen) toggleFullscreen()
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
    window.addWindowListener(object : WindowAdapter() {
        override fun windowActivated(event: WindowEvent) = viewport.redraw()

        override fun windowClosing(event: WindowEvent) {
            if (closing || flushing || dialogs.active || state.movingToTrash) return
            flushing = true
            state.flushEdits {
                flushing = false
                if (state.hasUnsavedEdits) dialogs.confirmDiscard(::closeEditor) else closeEditor()
            }
        }
    })
    fun loadWorkspace() {
        viewport.hostShown()
        state.refreshViewport()
        initialFolder?.let { folder -> state.openFolder(folder, layout.photo.takeIf { folder == layout.folder }) }
    }
    if (windows) {
        showWindowsEditor(window, compose, layout.maximized, ::layoutWindow, startupTrace, ::loadWorkspace)
    } else {
        window.isVisible = true
        startupTrace("Window shown")
        loadWorkspace()
    }
}

internal const val defaultHealingBrushRadius = 0.014f
internal const val defaultMaskBrushRadius = 0.035f
internal const val defaultMaskBrushFeather = 0.55f

internal class EditorState(
    private val viewport: NativeViewport,
    testPattern: Boolean,
    defaults: CameraDefaults,
) {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val sidecarIo = Dispatchers.IO.limitedParallelism(1)
    private val maskIo = Dispatchers.IO.limitedParallelism(1)
    val processing = ProcessingPreferences()
    var savingProcessingMode by mutableStateOf(false)
        private set
    var savingCameraDefaults by mutableStateOf(false)
        private set
    private val automaticMasks = AutomaticMasks(processing)
    private val photoModelAssets = PhotoModel.entries.associateWith(::PhotoModelAssets)
    private val raw = RawRequest()
    private val lensCaRequest = RawRequest()
    private val previewFrames = PreviewFrameCache(processing.rawCache)
    val fullRawUsage get() = previewFrames.fullUsage
    val smallRawUsage get() = previewFrames.overviewUsage
    private val readAhead = RawReadAhead(io, previewFrames)
    private var browseDirection = 1
    private var requestDetail: CompletableDeferred<Unit>? = null
    private val catalog = Catalog()
    private val semanticSearch = SemanticSearch(catalog, processing)
    val semantic = SemanticBrowser(semanticSearch, io)
    val catalogue = CatalogueBrowser(catalog, semanticSearch, io)
    private val editedThumbnails = EditedThumbnails()
    private val uneditedThumbnail = Edit()
    private val sessions = mutableStateMapOf<PhotoId, EditSession>()
    private val pendingSaves = linkedSetOf<PhotoId>()
    private val autoSaveTimer = Timer(550) { savePendingEdits() }.apply { isRepeats = false }
    private var afterFlush: (() -> Unit)? = null
    private var folderJob: Job? = null
    private var revealedPhoto: PhotoId? = null
    private var previewJob: Job? = null
    private var lensCaJob: Job? = null
    private var lensCaSequence = 0L
    private var pendingLensCa: Boolean? = null
    private var failedLensCa: Boolean? = null
    private val lensCaProgress = "Developing lens correction…"
    private var cameraJob: Job? = null
    private val bm3dWorker = Dispatchers.IO.limitedParallelism(1)
    private data class Bm3dWork(val request: Bm3dRequest, val key: Bm3dCacheKey, val previous: Bm3dSettings)
    val runningDenoiseMethod get() = bm3dWork?.key?.settings?.method ?: edit.bm3d.method
    private data class Bm3dResult(val image: DenoisedPreview, val fromDisk: Boolean)
    private var bm3dWork by mutableStateOf<Bm3dWork?>(null)
    private var shownBm3d: Pair<Bm3dCacheKey, DenoisedPreview>? = null
    private var previewStamp: ImageSourceStamp? = null
    private var skippedBm3d: Bm3dSettings? = null
    var bm3dProgress by mutableFloatStateOf(0f)
        private set
    var bm3dCancelling by mutableStateOf(false)
        private set
    var bm3dCpuFallback by mutableStateOf(false)
        private set
    private val bm3dTimer = Timer(100) {
        bm3dWork?.let {
            val (progress, cpuFallback) = it.request.progress()
            bm3dProgress = if (cpuFallback && !bm3dCpuFallback) progress else maxOf(bm3dProgress, progress)
            bm3dCpuFallback = cpuFallback
        }
    }
    private var folderGeneration = 0L
    private var imageGeneration = 0L
    private var lutRequest = 0L
    private var closed = false

    var folder by mutableStateOf<Path?>(null)
        private set
    var catalogRoot by mutableStateOf<String?>(null)
        private set
    var catalogExpanded by mutableStateOf(false)
        private set
    var catalogRoots by mutableStateOf(emptyList<CatalogRoot>())
        private set
    var namedCatalogues by mutableStateOf(emptyList<NamedCatalogue>())
        private set
    val activeCatalogueDirectory = runCatching { catalogDirectory.toAbsolutePath().normalize() }.getOrNull()
    var nextCatalogue by mutableStateOf<Path?>(null)
        private set
    var catalogPlan by mutableStateOf<CatalogPlan?>(null)
        private set
    var catalogImport by mutableStateOf<CatalogImport?>(null)
        private set
    var catalogTask by mutableStateOf<String?>(null)
        private set
    var catalogMessage by mutableStateOf<String?>(null)
        private set
    var catalogRestored by mutableStateOf<Path?>(null)
        private set
    val usingRestoredCatalog: Boolean get() = catalogDirectory != composeConfigDirectory
    var catalogImporting by mutableStateOf(false)
        private set
    private var catalogPlanPath: Path? = null
    private val pauseCatalogImport = AtomicBoolean()
    var photoFocusRequest by mutableIntStateOf(0)
        private set
    private var folderPhotos by mutableStateOf(emptyList<Photo>())
    private var photoMetadata by mutableStateOf(emptyMap<Path, PhotoMetadata>())
    var lutLibraryRevision by mutableIntStateOf(0)
        private set
    var cameraDefaults by mutableStateOf(defaults)
        private set
    val currentCamera: String? get() = selected?.let(::metadataOf)?.camera
    val knownCameras: List<String> get() = photoMetadata.values.mapNotNull { it.camera }.distinct().sorted()
    val folderPhotoCount get() = folderPhotos.size
    var photoSearch by mutableStateOf("")
        private set
    var photoSort by mutableStateOf(PhotoSort.NameAscending)
        private set
    var minimumRating by mutableStateOf(0)
        private set
    var flagFilter by mutableStateOf(FlagFilter.All)
        private set
    var colorFilter by mutableStateOf<PhotoColorLabel?>(null)
        private set
    var captureFilter by mutableStateOf(CaptureMetadata())
        private set
    var folderCaptureChoices by mutableStateOf(CaptureChoices())
        private set
    var libraryVisible by mutableStateOf(false)
        private set
    var settingsVisible by mutableStateOf(false)
        private set
    var photoFullscreen by mutableStateOf(false)
        private set
    private var fullscreenTransform = PreviewTransform()
    val canShowPhotoFullscreen: Boolean get() = !libraryVisible && !settingsVisible &&
        cullPhotos == null && !cropping && (canZoom || pattern && gpuError == null)
    private var selectionAnchor: PhotoId? = null
    var cullPhotos by mutableStateOf<List<Photo>?>(null)
        private set
    var seriesReview by mutableStateOf<SeriesReview?>(null)
        private set
    val reviewingSeries get() = seriesReview != null && cullPhotos == null
    private var cullFromCatalogue = false
    var useComparisonCrops by mutableStateOf(false)
        private set
    var focusedCull by mutableIntStateOf(0)
        private set
    private data class LoadedPhoto(val image: PreviewImage, val stamp: ImageSourceStamp, val warning: String? = null)
    private var cullLoads by mutableStateOf<Map<Pair<Path, Boolean>, Result<LoadedPhoto>>>(emptyMap())
    private fun cullKey(photo: Photo): Pair<Path, Boolean> =
        photo.path to (photo.format == PhotoFormat.Raw && sessions[photo.id]?.current?.edit?.usesLensCa == true)
    val canCullSelection: Boolean get() = !catalogImporting && !changingCopies && marked.size in 2..maxComparisonPhotos &&
        markedPhotos.all { it.editable }
    val canZoomCull: Boolean get() = cullLoads.values.any { it.isSuccess } && gpuError == null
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
    var overview by mutableStateOf<DevelopedRaw?>(null)
        private set
    private var cameraPixels by mutableStateOf<PreviewPixels?>(null)
    var pattern by mutableStateOf(testPattern)
        private set
    private var previewGrid by mutableStateOf(CompositionGrid.None)
    private var cropGrid by mutableStateOf(CompositionGrid.None)
    val compositionGrid get() = if (cropping) cropGrid else previewGrid
    var clipping by mutableStateOf(false)
        private set
    var viewTransform by mutableStateOf(PreviewTransform())
        private set
    var comparison by mutableStateOf(Comparison.Off)
        private set
    private var lastBeforeComparison = Comparison.Before
    private var splitPosition = 0.5f
    val camera: Boolean get() = comparison == Comparison.Camera && cameraPixels != null
    val cameraLoading: Boolean get() = comparison.camera && cameraPixels == null
    val comparisonLabel: String get() {
        val jpeg = cameraPixels?.takeIf { comparison.camera } ?: return comparison.label
        return if (jpeg.width == pixels?.width && jpeg.height == pixels?.height) comparison.label
        else "${comparison.label} · JPEG ${jpeg.width} × ${jpeg.height}"
    }
    var cropDraft by mutableStateOf<CropDraft?>(null)
        private set
    private var straightenJob by mutableStateOf<Job?>(null)
    val straightening get() = straightenJob != null
    var drawingHorizon by mutableStateOf(false)
        private set
    private var horizonLine: HorizonLine? = null
    var drawingPerspective by mutableStateOf(false)
        private set
    var guideDirection by mutableStateOf(GuideDirection.Vertical)
        private set
    var perspectiveGuides by mutableStateOf(emptyList<PerspectiveGuide>())
        private set
    private var activeGuide by mutableStateOf<PerspectiveGuide?>(null)
    private var perspectiveJob by mutableStateOf<Job?>(null)
    val solvingPerspective get() = perspectiveJob != null
    var pickingWhiteBalance by mutableStateOf(false)
        private set
    var healingBrush by mutableStateOf(false)
        private set
    var brushRadius by mutableFloatStateOf(defaultHealingBrushRadius)
        private set
    var selectedMask by mutableStateOf<Int?>(null)
        private set
    var maskTool by mutableStateOf<MaskKind?>(null)
        private set
    var maskCombine by mutableStateOf<MaskCombine?>(null)
        private set
    private var maskJob by mutableStateOf<Job?>(null)
    private var maskPreparationJob by mutableStateOf<Job?>(null)
    private var maskIdleJob: Job? = null
    val preparingMask get() = maskPreparationJob != null
    private var maskRequest = 0L
    var automaticMaskWork by mutableStateOf<MaskKind?>(null)
        private set
    var automaticMaskStatus by mutableStateOf<String?>(null)
        private set
    private val photoModelFolders = mutableStateMapOf<PhotoModel, Path>().apply {
        for ((model, assets) in photoModelAssets) assets.configuredDirectory()?.let { put(model, it) }
        configureNind(this[PhotoModel.Nind])
    }
    val people = PeopleBrowser(catalog, io, catalogue) { photoModelFolders[PhotoModel.People] }
    private var photoModelDownloadJob: Job? = null
    var photoModelDownloading by mutableStateOf<PhotoModel?>(null)
        private set
    var photoModelProgress by mutableStateOf<ModelDownloadProgress?>(null)
        private set
    private val photoModelErrors = mutableStateMapOf<PhotoModel, String>()
    val photoModelRuntimeReady get() = onnxRuntimePath() != null
    fun photoModelReady(model: PhotoModel) = model in photoModelFolders
    fun photoModelError(model: PhotoModel) = photoModelErrors[model]
    fun photoModelMegabytes(model: PhotoModel) = photoModelAssets.getValue(model).modelMegabytes
    fun automaticMaskReady(kind: MaskKind) = photoModelRuntimeReady && photoModelReady(maskModel(kind))

    private fun maskModel(kind: MaskKind) = if (kind == MaskKind.Sky) PhotoModel.Sky else PhotoModel.Mask
    var showMaskOverlay by mutableStateOf(false)
        private set
    var maskRadius by mutableFloatStateOf(defaultMaskBrushRadius)
        private set
    var maskFeather by mutableFloatStateOf(defaultMaskBrushFeather)
        private set
    var eraseMask by mutableStateOf(false)
        private set
    val localMasks: List<LocalMask> get() = session?.current?.masks.orEmpty()
    val canMask: Boolean get() = canAdjust && pixels?.supportsHealing() == true && session != null &&
        !cropping && !applyingEdits && cullPhotos == null
    private var healingJob by mutableStateOf<Job?>(null)
    private var healingRequest = 0L
    val findingHealingSource get() = healingJob != null
    var copyingPhoto by mutableStateOf(false)
        private set
    var brushPhoto by mutableStateOf<Photo?>(null)
        private set
    private var brushRequest by mutableStateOf<Bm3dRequest?>(null)
    private var brushSource by mutableStateOf<BrushSource?>(null)
    private var brushDevelopment: Pair<Bm3dSettings, Boolean>? = null
    private var previewBrushSource by mutableStateOf(false)
    val showingBrushSource get() = previewBrushSource && brushReady
    val loadingBrushPhoto get() = brushRequest != null
    val brushReady get() = brushSource != null
    val cropping: Boolean get() = cropDraft != null
    var session by mutableStateOf<EditSession?>(null)
        private set
    var marked by mutableStateOf(emptySet<PhotoId>())
        private set
    val markedPhotos: List<Photo> get() = if (marked.isEmpty()) emptyList() else folderPhotos.filter { it.id in marked }
    private var exportRequest: ExportRequest? = null
    var exportProgress by mutableStateOf<ExportProgress?>(null)
        private set
    var exportCancelling by mutableStateOf(false)
        private set
    var lastExportDirectory: Path? = null
        private set
    var saving by mutableStateOf(false)
        private set
    var applyingEdits by mutableStateOf(false)
        private set
    var changingCopies by mutableStateOf(false)
        private set
    var movingToTrash by mutableStateOf(false)
        private set
    var copiedEdits by mutableStateOf<EditSelection?>(null)
        private set
    private var editCopyGeneration = 0L
    private var presetPreview: Pair<PhotoId, EditSelection>? = null
    private var patternExposure by mutableFloatStateOf(0f)

    val canAdjust: Boolean get() = gpuError == null && (pixels != null || pattern) && !camera
    val bm3dRunning: Boolean get() = bm3dWork != null
    val bm3dReady: Boolean get() = activeBm3d() != null
    val bm3dUsedCpuFallback: Boolean get() = activeBm3d()?.cpuFallback == true
    val canUseBm3d: Boolean get() = canAdjust && pixels?.supportsHealing() == true && session != null &&
        !libraryVisible && !settingsVisible && cullPhotos == null && !cropping && exportProgress == null
    val canZoom: Boolean get() = gpuError == null && (pixels != null || overview != null) && !cropping
    val canCompare: Boolean get() = canZoom && pixels != null && session != null
    val hasCameraComparison: Boolean get() = pixels is DevelopedRaw && selected?.raster != null
    val canPickWhiteBalance: Boolean get() = canAdjust && pixels is DevelopedRaw && !cropping
    val canHeal: Boolean get() = canAdjust && pixels?.supportsHealing() == true && session != null &&
        !cropping && !applyingEdits && cullPhotos == null
    val edit: Edit get() = session?.current?.edit ?: Edit(exposure = patternExposure)
    val canSave: Boolean get() = selected != null && session?.let { it.current != it.saved } == true && !saving && !cropping
    val canCopyEdits: Boolean get() = session != null && canAdjust && !cropping
    val canChangePhotoEdits: Boolean get() = !catalogImporting && !applyingEdits && !changingCopies &&
        !cropping && cullPhotos == null
    val canResetEdits: Boolean get() = canAdjust && canChangePhotoEdits && !healingBrush && presetPreview == null &&
        (session?.current?.let { it != it.withoutAdjustments() } ?: (pattern && patternExposure != 0f))
    val canApplyEdits: Boolean get() = canChangePhotoEdits && (selected != null || marked.isNotEmpty())
    fun canModifyPhotos(photos: List<Photo>) = canChangePhotoEdits && photos.isNotEmpty() && photos.all(Photo::editable)

    suspend fun photoDescription(variant: Long) = withContext(Dispatchers.IO) { catalog.photoDescription(variant) }

    suspend fun updatePhotoDescription(variants: List<Long>, changes: Map<DescriptionField, String>) {
        val count = withContext(Dispatchers.IO) { catalog.updatePhotoDescription(variants, changes) }
        catalogue.invalidate()
        showNotice(if (count == 1) "Updated metadata for 1 photo." else "Updated metadata for $count photos.")
    }
    val canPreviewPreset: Boolean get() = canApplyEdits && canCopyEdits && !libraryVisible &&
        !healingBrush && !pickingWhiteBalance
    fun canCreateCopyOf(photo: Photo) = canChangePhotoEdits && photo.editable && !saving
    fun canRemoveCopyOf(photo: Photo) = photo.id.copy > 0 && canCreateCopyOf(photo) && exportProgress == null
    val canCreateCopy: Boolean get() = selected?.let(::canCreateCopyOf) == true
    val canRemoveCopy: Boolean get() = selected?.let(::canRemoveCopyOf) == true
    private val saveAllPhotos: List<Photo> get() = if (cullFromCatalogue) cullPhotos.orEmpty() else folderPhotos
    val usesCatalogueResults: Boolean get() = catalogue.scope != null || catalogRoot != null && catalogue.query.isNotBlank()
    val canSaveAll: Boolean get() = !saving && !cropping && saveAllPhotos.any { photo ->
        sessions[photo.id]?.let { it.current != it.saved } == true
    }
    private fun exportPhotos(): List<Photo> = cullPhotos ?: when {
        libraryVisible && semantic.visible -> listOfNotNull(semantic.selected.takeUnless { semantic.searching })
        libraryVisible && usesCatalogueResults ->
            if (catalogue.loading && catalogue.nextOffset == null) emptyList() else catalogue.selection
        marked.isEmpty() -> listOfNotNull(selected)
        else -> markedPhotos
    }
    fun exportTargets(): List<Photo> = exportPhotos().let {
        if (cullPhotos != null || libraryVisible && (usesCatalogueResults || semantic.visible)) it
        else photoSort.order(it, photoMetadata)
    }
    fun canExport(photos: List<Photo>) = !catalogImporting && exportProgress == null && !bm3dRunning &&
        !changingCopies && !cropping && photos.isNotEmpty() && photos.all(Photo::editable)
    val canExport: Boolean get() = canExport(exportPhotos())

    fun activeShortcutPhoto(): Photo? = when {
        cullPhotos != null -> cullPhotos?.getOrNull(focusedCull)
        libraryVisible && semantic.visible -> semantic.selected.takeUnless { semantic.searching }
        libraryVisible && usesCatalogueResults -> catalogue.selected.takeUnless { catalogue.loading && catalogue.nextOffset == null }
        else -> selected
    }

    fun shortcutPhotos(): List<Photo> = if (libraryVisible) exportTargets() else listOfNotNull(activeShortcutPhoto())

    fun trashTargets(clicked: Photo? = null): List<Photo> {
        if (!canChangePhotoEdits || reviewingSeries || movingToTrash || exportProgress != null || photoFullscreen || settingsVisible ||
            healingBrush || maskTool != null || pickingWhiteBalance || afterFlush != null) return emptyList()
        val visible = if (libraryVisible && !usesCatalogueResults && !semantic.visible && marked.isNotEmpty())
            photos.filter { it.id in marked } else shortcutPhotos()
        val targets = if (clicked != null && visible.none { it.id == clicked.id }) listOf(clicked) else visible
        if (targets.any { !it.editable }) return emptyList()
        val originals = targets.filter { it.id.copy == 0 }
        val paths = originals.mapTo(hashSetOf(), Photo::path)
        return if (targets.any { it.path !in paths }) emptyList() else originals
    }

    fun openActiveGalleryPhoto() {
        val photo = activeShortcutPhoto() ?: return
        if (semantic.visible || usesCatalogueResults) openCataloguePhoto(photo)
        else if (photo.available) showLibrary(false)
    }

    suspend fun exportSourceDimensions(photos: List<Photo>): Map<Path, PixelSize> = withContext(Dispatchers.IO) {
        photos.asSequence().filter(Photo::available).distinctBy(Photo::path).mapNotNull { photo ->
            ensureActive()
            val path = photo.path
            val size = runCatching {
                if (photo.format == PhotoFormat.Raw) previewFrames.rawDimensions(ImageSourceStamp.read(path))
                else {
                    val raster = IntArray(2)
                    if (nativeImages.export_raster_dimensions(path.toString(), raster) == 0) PixelSize(raster[0], raster[1]) else null
                }
            }.getOrNull()
            size?.let { path to it }
        }.toMap()
    }

    fun exportDimensions(photo: Photo, edge: Int, cached: PixelSize?): PixelSize? {
        val source = if (cullPhotos != null) cullLoads[cullKey(photo)]?.getOrNull()?.image
            else pixels.takeIf { selected?.path == photo.path && !camera }
        val size = source?.let { PixelSize(it.sourceWidth, it.sourceHeight) } ?: cached ?: return null
        val edit = sessions[photo.id]?.current?.edit ?: photo.storedEdit ?: Edit()
        val result = IntArray(2)
        val code = nativeImages.export_output_dimensions(edit.native(), Edit.NATIVE_LENGTH.toLong(), size.width, size.height, edge, result)
        return if (code == 0) PixelSize(result[0], result[1]) else null
    }
    val hasUnsavedEdits: Boolean get() = sessions.values.any { it.current != it.saved }
    val previewLabel: String? get() = when {
        showingBrushSource -> "Source · ${brushPhoto?.name}"
        camera -> "Camera JPEG reference"
        pixels is DevelopedRaw -> "Developed RAW"
        pixels?.mode == 4 -> "JPEG companion"
        else -> null
    }

    init {
        people.open()
        io.coroutineContext[Job]?.invokeOnCompletion {
            raw.close()
            readAhead.close()
            lensCaRequest.close()
            semantic.close()
            catalog.close()
        }
    }

    private fun sessionFor(path: PhotoId, initial: SavedRecipe): EditSession = sessions.getOrPut(path) {
        EditSession(initial) {
            pendingSaves.add(path)
            if (!saving && afterFlush == null) autoSaveTimer.restart()
        }
    }

    private fun invalidateImage(next: Path? = null): Long {
        val generation = ++imageGeneration
        readAhead.select(next, if (next == null) emptyList() else neighbourTargets())
        requestDetail = null
        overview?.dispose()
        overview = null
        ++lutRequest
        presetPreview = null
        exitHealing()
        stopMasks()
        fullscreenTransform = PreviewTransform()
        raw.update(generation)
        cancelLensCaDevelopment()
        failedLensCa = null
        previewJob?.cancel()
        cameraJob?.cancel()
        bm3dWork?.request?.cancel()
        bm3dWork = null
        bm3dTimer.stop()
        shownBm3d?.second?.release()
        shownBm3d = null
        skippedBm3d = null
        return generation
    }

    private fun cancelLensCaDevelopment() {
        if (pendingLensCa == null) return
        pendingLensCa = null
        lensCaRequest.update(++lensCaSequence)
        lensCaJob?.cancel()
        if (message == lensCaProgress) message = null
    }

    private fun syncLensCaDevelopment(requested: Boolean): Boolean {
        val current = pixels as? DevelopedRaw ?: return true
        val photo = selected ?: return true
        if (!current.lens.hasLensfunCa || current.lensCaRequested == requested) {
            cancelLensCaDevelopment()
            if (failedLensCa != null) message = null
            failedLensCa = null
            return true
        }
        if (pendingLensCa == requested || failedLensCa == requested) return false

        cancelLensCaDevelopment()
        failedLensCa = null
        pendingLensCa = requested
        message = lensCaProgress
        val sequence = ++lensCaSequence
        val generation = imageGeneration
        val stamp = current.sourceStamp
        lensCaRequest.update(sequence)
        lensCaJob = io.launch {
            val result = runCatching {
                val image = previewFrames.develop(stamp, lensCaRequest, sequence, requested)
                if (!PreviewFrameCache.stillCurrent(stamp)) {
                    image.dispose()
                    error("The image source changed while developing the lens correction.")
                }
                image
            }
            EventQueue.invokeLater {
                val image = result.getOrNull()
                if (closed || sequence != lensCaSequence || generation != imageGeneration || photo.id != selected?.id) {
                    image?.dispose()
                    return@invokeLater
                }
                pendingLensCa = null
                if (image == null) {
                    failedLensCa = requested
                    message = result.exceptionOrNull()?.message ?: "Could not develop the lens correction."
                    return@invokeLater
                }
                val previous = pixels
                pixels = image
                message = null
                cancelBm3d()
                skippedBm3d = null
                refreshViewport()
                previous?.dispose()
            }
        }
        return false
    }

    private fun clearImage() {
        val previous = pixels
        pixels = null
        previewStamp = null
        cameraPixels = null
        comparison = Comparison.Off
        splitPosition = 0.5f
        replaceCropDraft(null)
        drawingHorizon = false
        horizonLine = null
        pickingWhiteBalance = false
        viewTransform = PreviewTransform()
        session?.finish()
        session = null
        refreshViewport()
        previous?.dispose()
    }

    fun openFolder(path: Path, preferredPhoto: String? = null) = openFolder(path, preferredPhoto, null)

    private fun openFolder(path: Path, preferredPhoto: String?, requestedPhoto: PhotoId?) {
        if (catalogImporting) return
        if (cullPhotos != null) endCulling()
        if (seriesReview != null) endSeries()
        if (requestedPhoto == null) {
            semantic.reset()
            catalogue.type("")
            catalogue.browse(null)
        }
        revealedPhoto = requestedPhoto
        val directory = path.toAbsolutePath().normalize()
        val generation = ++folderGeneration
        folderJob?.cancel()
        invalidateImage()
        folder = directory
        catalogRoot = null
        if (catalogPlanPath != directory) {
            catalogPlanPath = null
            catalogPlan = null
            catalogImport = null
        }
        folderPhotos = emptyList()
        folderCaptureChoices = CaptureChoices()
        photoMetadata = emptyMap()
        photoSearch = ""
        photos = emptyList()
        marked = emptySet()
        selectionAnchor = null
        selectedIndex = -1
        pattern = false
        message = "Reading folder…"
        clearImage()

        folderJob = io.launch {
            val result = runCatching {
                catalog.folder(directory, requestedPhoto)?.let { Triple(it.photos, it.root, it.notice) } ?: Triple(scanPhotos(directory).map { photo ->
                    ensureActive()
                    val saved = runCatching { loadSavedRecipe(photo.id) }.getOrNull()
                    photo.withSavedRecipe(saved)
                }, null, null)
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != folderGeneration) return@invokeLater
                result.onSuccess { (entries, root, warning) ->
                    catalogRoot = root
                    if (root != null) {
                        photoSearch = ""
                        people.sync()
                    }
                    if (semantic.visible) semantic.refresh()
                    for (photo in entries) {
                        val active = sessions[photo.id] ?: continue
                        if (photo.catalogVersion != active.catalogVersion && active.committed == active.saved) {
                            sessions.remove(photo.id)
                        }
                    }
                    folderPhotos = entries
                    folderCaptureChoices = CaptureChoices.from(entries.map(Photo::capture))
                    if (warning != null) notice = warning
                    if (entries.isEmpty()) message = "No CR3, JPEG or PNG files in this folder."
                    else updateFilteredPhotos(preferredPhoto)
                }.onFailure { message = it.message ?: "Could not read the selected folder." }
            }
            val batches = result.getOrNull()?.first.orEmpty().filter { it.available }.distinctBy { it.path }.chunked(12)
            batches.forEachIndexed { index, photos ->
                val metadata = photos.mapNotNull { photo ->
                    ensureActive()
                    runCatching { readPhotoMetadata(photo) }.getOrNull()?.let { photo.path to it }
                }
                EventQueue.invokeLater {
                    if (closed || generation != folderGeneration) return@invokeLater
                    photoMetadata = photoMetadata + metadata
                    if (catalogRoot == null && (index == 0 || index == batches.lastIndex)) {
                        folderCaptureChoices = CaptureChoices.from(folderPhotos.map(::captureFor))
                    }
                    if (photoSort.column != PhotoColumn.Name || catalogRoot == null && captureFilter != CaptureMetadata()) {
                        updateFilteredPhotos()
                    }
                }
                yield()
            }
        }
    }

    fun metadataOf(photo: Photo): PhotoMetadata? = photoMetadata[photo.path]

    private fun captureFor(photo: Photo): CaptureMetadata {
        if (photo.catalogVersion != null) return photo.capture
        val metadata = metadataOf(photo) ?: return photo.capture
        return photo.capture.copy(date = metadata.captured?.toLocalDate()?.toString(), camera = metadata.camera,
            aperture = metadata.aperture, exposureTime = metadata.seconds, iso = metadata.iso, focalLength = metadata.focalLength)
    }

    fun openCataloguePhoto(photo: Photo) {
        if (catalogImporting || !libraryVisible || !photo.available) return
        if (!semantic.visible) catalogue.focus(photo)
        openFolder(photo.path.parent, photo.name, photo.id)
        showLibrary(false)
    }

    fun saveCameraDefaults(settings: CameraDefaultSettings, complete: (Result<CameraDefaults>) -> Unit) {
        if (savingCameraDefaults) return
        savingCameraDefaults = true
        io.launch {
            val result = runCatching { CameraDefaultsStore.save(settings) }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                savingCameraDefaults = false
                result.onSuccess { cameraDefaults = it }
                complete(result)
            }
        }
    }

    private fun loadPhotoRecipe(id: PhotoId): SavedRecipe {
        val saved = catalog.load(id) ?: loadSavedRecipe(id)
        if (saved.exists) return saved
        val format = photoFormat(id.source) ?: return saved
        val defaults = cameraDefaults
        if (!defaults.appliesTo(format)) return saved
        val camera = if (defaults.usesCameraMetadata) {
            photoMetadata[id.source]?.camera ?: runCatching {
                readPhotoMetadata(Photo(id, format, null)).camera
            }.getOrNull()
        } else null
        val edit = defaults.initialEdit(format, camera) ?: return saved
        return saved.copy(recipe = saved.recipe.copy(edit = edit))
    }

    fun showCatalog(show: Boolean) {
        catalogExpanded = show
        if (show) {
            showLibrary(true)
            if (catalogue.scope?.peoplePage != null) catalogue.browse(CatalogueScope())
            refreshCatalogRoots()
        }
    }

    fun refreshCatalogRoots() {
        if (catalogTask != null) return
        runCatalogTask("Reading catalogue…", catalog::roots) { catalogRoots = it }
    }

    fun refreshNamedCatalogues() {
        io.launch(sidecarIo) {
            val result = runCatching(NamedCatalogues::load)
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                result.onSuccess { namedCatalogues = it }
                    .onFailure { catalogMessage = it.message ?: "Could not read catalogue names." }
            }
        }
    }

    fun createNamedCatalogue(name: String, parent: Path) {
        runCatalogTask("Creating catalogue…", { NamedCatalogues.create(name, parent) }) {
            namedCatalogues = it
            catalogMessage = "Created ${name.trim()}. Select it in Sources to open on restart."
        }
    }

    fun renameNamedCatalogue(entry: NamedCatalogue, name: String) {
        runCatalogTask("Renaming catalogue…", { NamedCatalogues.rename(entry.directory, name) }) {
            namedCatalogues = it
            catalogMessage = "Renamed catalogue to ${name.trim()}."
        }
    }

    fun selectNamedCatalogue(entry: NamedCatalogue) {
        runCatalogTask("Selecting catalogue…", {
            val path = entry.directory.takeUnless { it == composeConfigDirectory.toAbsolutePath().normalize() }
            require(path == null || Files.isRegularFile(path.resolve("catalog.sqlite3"))) {
                "Connect the disk containing ${entry.name} before opening it."
            }
            selectCatalogDirectory(path)
        }) {
            nextCatalogue = entry.directory
            catalogMessage = "${entry.name} will open the next time RapidRAW starts."
        }
    }

    fun planCatalogImport() {
        val path = folder ?: return
        if (catalogTask != null || catalogRoot != null) return
        runCatalogTask("Checking for photos and sidecars…", { catalog.plan(path) }) { plan ->
            if (folder == path) {
                catalogPlanPath = path
                catalogPlan = plan
                catalogImport = null
            }
        }
    }

    fun startCatalogImport() {
        val path = catalogPlanPath?.takeIf { it == folder } ?: return
        if (catalogTask != null || catalogRoot != null || cullPhotos != null || exportProgress != null) return
        val retryBlocked = catalogImport?.blocked?.let { it > 0 } == true
        pauseCatalogImport.set(false)
        catalogImporting = true
        catalogTask = "Saving current edits…"
        catalogMessage = null
        flushEdits {
            if (hasUnsavedEdits) {
                catalogImporting = false
                catalogTask = null
                catalogMessage = "Save the remaining edits before importing this folder."
                return@flushEdits
            }
            catalogTask = "Importing photos and sidecars…"
            io.launch(sidecarIo) {
                val result = runCatching {
                    val roots = catalog.roots()
                    if (roots.isNotEmpty() && roots.none { it.path == path }) {
                        val automatic = Files.createDirectories(catalogDirectory.resolve("migration-backups"))
                        catalog.backup(catalogDestination(automatic, "Before import"))
                    }
                    var progress = catalog.begin(path)
                    if (retryBlocked && !progress.ready && progress.blocked > 0) progress = catalog.retry(progress.root)
                    val initial = progress
                    EventQueue.invokeLater { if (!closed) catalogImport = initial }
                    while (!progress.ready && !pauseCatalogImport.get() && progress.completed + progress.blocked < progress.photos) {
                        ensureActive()
                        progress = catalog.importBatch(progress.root)
                        val update = progress
                        EventQueue.invokeLater { if (!closed) catalogImport = update }
                    }
                    if (!progress.ready && !pauseCatalogImport.get() && progress.blocked == 0) {
                        ensureActive()
                        progress = catalog.activate(progress.root)
                    }
                    progress
                }
                EventQueue.invokeLater {
                    if (closed) return@invokeLater
                    catalogImporting = false
                    catalogTask = null
                    result.onSuccess { imported ->
                        catalogImport = imported
                        catalogMessage = when {
                            imported.ready -> "Imported ${imported.photos} photos and archived ${imported.archived} sidecars."
                            imported.blocked > 0 -> "Resolve ${imported.blocked} unreadable photo(s) before resuming."
                            else -> "Import paused. You can continue from this checkpoint."
                        }
                        if (imported.ready) {
                            catalogue.invalidate()
                            openFolder(path, selected?.name)
                        }
                    }.onFailure { catalogMessage = it.message ?: "Catalogue import failed." }
                    refreshCatalogRoots()
                }
            }
        }
    }

    fun pauseCatalog() {
        if (catalogImporting) pauseCatalogImport.set(true)
    }

    fun relinkCatalog(root: CatalogRoot, path: Path, addSource: (Path) -> Unit) {
        if (catalogTask != null || hasUnsavedEdits) {
            catalogMessage = "Save pending edits before changing a catalogue location."
            return
        }
        runCatalogTask("Verifying photos in the new folder…", { catalog.relink(root.id, path) }) { count ->
            catalogue.invalidate()
            people.sync()
            addSource(path)
            openFolder(path)
            catalogMessage = "Relinked $count photos."
            refreshCatalogRoots()
        }
    }

    fun backupCatalog(parent: Path) {
        val destination = catalogDestination(parent, "RapidRAW backup")
        runCatalogTask("Backing up the catalogue…", { catalog.backup(destination) }) { count ->
            catalogMessage = "Backed up the catalogue and $count LUT(s) to $destination."
        }
    }

    fun restoreCatalog(source: Path, parent: Path) {
        val destination = catalogDestination(parent, "RapidRAW restored")
        runCatalogTask("Verifying and restoring the backup…", {
            val count = Catalog.restore(source, destination)
            count to NamedCatalogues.rememberRestored(destination, destination.fileName.toString())
        }) { (count, entries) ->
            namedCatalogues = entries
            catalogRestored = destination
            catalogMessage = "Restored the catalogue and $count LUT(s) to $destination."
        }
    }

    fun useRestoredCatalog() {
        val destination = catalogRestored ?: return
        runCatalogTask("Selecting the restored catalogue…", { selectCatalogDirectory(destination) }) {
            catalogMessage = "Restart RapidRAW to open the restored catalogue."
            catalogRestored = null
            nextCatalogue = destination
        }
    }

    fun useDefaultCatalog() {
        runCatalogTask("Selecting the original catalogue…", { selectCatalogDirectory(null) }) {
            catalogMessage = "Restart RapidRAW to open the original catalogue."
            nextCatalogue = composeConfigDirectory.toAbsolutePath().normalize()
        }
    }

    private fun <T> runCatalogTask(label: String, task: () -> T, onComplete: (T) -> Unit) {
        if (catalogTask != null) return
        catalogTask = label
        io.launch(sidecarIo) {
            val result = runCatching(task)
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                catalogTask = null
                result.onSuccess(onComplete).onFailure { catalogMessage = it.message ?: "The catalogue operation failed." }
            }
        }
    }

    private fun catalogDestination(parent: Path, label: String): Path {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("uuuu-MM-dd HHmmss"))
        val suffix = UUID.randomUUID().toString().take(8)
        return parent.resolve("$label $stamp $suffix")
    }

    fun showPeople(page: PeoplePage = PeoplePage()) {
        showLibrary(true)
        showCatalog(false)
        semantic.reset()
        searchPhotos("")
        page.variant?.takeIf { page.inPhoto }?.let(people::prioritize)
        catalogue.browse(CatalogueScope(peoplePage = page))
    }

    fun showPersonPhotos(ids: Set<Long>, confirmedOnly: Boolean = false) {
        showLibrary(true)
        semantic.reset()
        searchPhotos("")
        catalogue.browse(CatalogueScope(people = ids, confirmedOnly = confirmedOnly))
    }

    fun filterPeople(ids: Set<Long>, confirmedOnly: Boolean) {
        val source = catalogue.scope ?: CatalogueScope(folder = folder.takeIf { catalogRoot != null })
        catalogue.browse(if (ids.isEmpty() && source.folder != null) null
            else source.copy(people = ids, confirmedOnly = confirmedOnly && ids.isNotEmpty()))
    }

    fun searchPhotos(query: String) {
        if (semantic.visible) semantic.reset()
        catalogue.type(query)
        val folderQuery = if (catalogue.scope == null && catalogRoot == null) catalogue.query else ""
        if (photoSearch != folderQuery) {
            photoSearch = folderQuery
            if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
        }
    }

    fun sortPhotos(sort: PhotoSort) {
        if (photoSort == sort) return
        photoSort = sort
        if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
    }

    fun ratingOf(photo: Photo): Int = sessions[photo.id]?.current?.rating ?: photo.storedRating

    fun flagOf(photo: Photo): PhotoFlag = sessions[photo.id]?.current?.flag ?: photo.storedFlag

    fun organizationOf(photo: Photo): PhotoOrganization =
        sessions[photo.id]?.current?.organization ?: photo.storedOrganization

    fun hasPhotoEdits(photo: Photo): Boolean {
        val committed = sessions[photo.id]?.committed
        val edit = committed?.edit ?: photo.storedEdit.takeIf { photo.storedFromSidecar } ?: return false
        val initial = cameraDefaults.initialEdit(photo.format, metadataOf(photo)?.camera) ?: Edit()
        val healing = committed?.healing ?: photo.storedHealing
        val masks = committed?.masks ?: photo.storedMasks
        return edit != initial || healing != HealingRecipe.Empty || masks.isNotEmpty()
    }

    private fun initialPhotoEdit(photo: Photo): Edit? = if (photo.storedFromSidecar) photo.storedEdit
        else cameraDefaults.initialEdit(photo.format, metadataOf(photo)?.camera ?: photo.capture.camera)

    fun thumbnailEditOf(photo: Photo): ThumbnailEdits? {
        val committed = sessions[photo.id]?.committed
        val edit = committed?.edit ?: initialPhotoEdit(photo) ?: return null
        val healing = committed?.healing ?: photo.storedHealing
        val masks = committed?.masks ?: photo.storedMasks
        val thumbnailEdit = if (edit.bm3d.enabled) edit.copy(bm3d = Bm3dSettings()) else edit
        return ThumbnailEdits(thumbnailEdit, healing, masks).takeUnless {
            thumbnailEdit == uneditedThumbnail && healing == HealingRecipe.Empty && masks.isEmpty()
        }
    }

    suspend fun loadEditedThumbnail(photo: Photo, edit: ThumbnailEdits): ImageBitmap? {
        // Let the visible RAW load supply the same source to the thumbnail worker.
        if (photo.format == PhotoFormat.Raw && photo.path == selected?.path && pixels == null) {
            previewJob?.join()
        }
        val activeRaw = (pixels as? DevelopedRaw)?.takeIf { it.sourceStamp.source == photo.path }
        return editedThumbnails.load(photo.id, edit, activeRaw)
    }

    fun filterByFlag(filter: FlagFilter) {
        if (flagFilter == filter) return
        flagFilter = filter
        if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
    }

    fun filterByColor(filter: PhotoColorLabel?) {
        if (colorFilter == filter) return
        colorFilter = filter
        if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
    }

    fun filterByCapture(filter: CaptureMetadata) {
        if (captureFilter == filter) return
        captureFilter = filter
        if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
    }

    fun showLibrary(show: Boolean) {
        if (show == libraryVisible || cropping || cullPhotos != null || (!show && catalogImporting)) return
        if (show) {
            readAhead.select(null)
            exitHealing()
            stopMasks()
            session?.finish()
        }
        libraryVisible = show
        updateViewportVisibility()
        if (!show && pixels == null && previewJob?.isActive != true) selected?.let(::loadSelection)
        if (!show) (pixels as? DevelopedRaw)?.let(::preloadNeighbours)
        refreshViewport()
        focusPhoto()
    }

    fun selectProcessingMode(mode: ProcessingMode = processing.mode, cache: RawCacheSize = processing.rawCache) {
        val modeChanged = mode != processing.mode
        if (savingProcessingMode || (!modeChanged && processing.rawCache == cache) ||
            modeChanged && (semantic.indexing || semantic.preparing)) return
        savingProcessingMode = true
        io.launch {
            val result = runCatching {
                processing.save(mode, cache)
                previewFrames.resize(cache)
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                savingProcessingMode = false
                result.onSuccess {
                    processing.apply(mode, cache)
                    if (modeChanged) {
                        skippedBm3d = null
                        semantic.processingChanged()
                        refreshViewport()
                    }
                }.onFailure { notice = it.message ?: "Could not save the processing preference." }
            }
        }
    }

    private var maskSettingsRequested = false

    fun showMaskModelSettings() {
        maskSettingsRequested = true
        showSettings(true)
    }

    fun takeMaskSettingsRequest(): Boolean = maskSettingsRequested.also { maskSettingsRequested = false }

    fun showSettings(show: Boolean) {
        if (show == settingsVisible || cropping || cullPhotos != null || photoFullscreen) return
        settingsVisible = show
        if (show) readAhead.select(null)
        updateViewportVisibility()
        if (show) semantic.refresh()
        if (!show) {
            refreshViewport()
            (pixels as? DevelopedRaw)?.let(::preloadNeighbours)
        }
        focusPhoto()
    }

    private fun updateViewportVisibility() {
        viewport.setVisible(!libraryVisible && !settingsVisible)
    }

    fun showPhotoFullscreen(show: Boolean) {
        photoFullscreen = show
        if (show) fullscreenTransform = PreviewTransform()
        refreshViewport()
        focusPhoto()
    }

    fun selectInGrid(index: Int, extend: Boolean = false, toggle: Boolean = false) {
        val photo = photos.getOrNull(index) ?: return
        val previous = selected?.id
        val anchor = photos.indexOfFirst { it.id == (selectionAnchor ?: previous) }
        marked = when {
            extend && anchor >= 0 -> {
                val range = (minOf(anchor, index)..maxOf(anchor, index)).mapTo(linkedSetOf()) { photos[it].id }
                if (toggle) marked + range else range
            }
            toggle -> {
                val current = if (marked.isEmpty() && previous != null) setOf(previous) else marked
                if (photo.id in current) current.minusElement(photo.id) else current.plusElement(photo.id)
            }
            else -> emptySet()
        }
        if (!extend || anchor < 0) selectionAnchor = photo.id
        if (toggle && !extend && photo.id !in marked) {
            val next = photos.indexOfFirst { it.id in marked }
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
        marked = photos.mapTo(linkedSetOf()) { it.id }
        if (selected == null && photos.isNotEmpty()) select(0)
    }

    fun flagSelected(flag: PhotoFlag) {
        if (!canApplyEdits) return
        flagPhotos(if (marked.isEmpty()) listOfNotNull(selected?.id) else marked.toList(), flag)
    }

    fun flagPhotos(paths: List<PhotoId>, flag: PhotoFlag) = updatePhotoMetadata(paths) { it.copy(flag = flag) }

    fun labelPhotos(paths: List<PhotoId>, label: PhotoColorLabel) = updatePhotoMetadata(paths) { recipe ->
        recipe.copy(organization = recipe.organization.copy(color = label))
    }

    fun tagPhotos(paths: List<PhotoId>, tags: List<String>, mode: TagChange) = updatePhotoMetadata(paths) { recipe ->
        val existing = recipe.organization.tags
        val revised = when (mode) {
            TagChange.Replace -> tags
            TagChange.Add -> normalizedPhotoTags((existing + tags).asSequence())
            TagChange.Remove -> existing.filterNot { saved -> tags.any { it.equals(saved, ignoreCase = true) } }
        }
        recipe.copy(organization = recipe.organization.copy(tags = revised))
    }

    private fun updatePhotoMetadata(paths: List<PhotoId>, apply: (Recipe) -> Recipe) {
        if (applyingEdits || changingCopies || cropping || catalogImporting || paths.isEmpty()) return
        val missing = paths.filterNot(sessions::containsKey)
        applyingEdits = true
        io.launch {
            val recipes = missing.associateWith { path ->
                ensureActive()
                runCatching { loadPhotoRecipe(path) }
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                applyingEdits = false
                var unreadable = 0
                for (path in paths) {
                    val active = sessions[path] ?: recipes[path]?.getOrNull()?.let { sessionFor(path, it) }
                    if (active == null) {
                        unreadable++
                        continue
                    }
                    active.replace(apply(active.current))
                    if (cullPhotos == null && path == selected?.id) session = active
                }
                if (cullPhotos == null && (minimumRating > 0 || flagFilter != FlagFilter.All ||
                        colorFilter != null || photoSearch.isNotBlank())) {
                    updateFilteredPhotos()
                }
                notice = if (unreadable > 0) "Could not read edits for $unreadable photos." else null
                if (afterFlush != null) savePendingEdits()
            }
        }
    }

    fun beginSeries() {
        if (!libraryVisible || !canChangePhotoEdits || semantic.visible || seriesReview != null || movingToTrash) return
        val targets = if (usesCatalogueResults) catalogue.selection else photos.filter { it.id in marked }
        val originals = targets.filter { it.editable && it.id.copy == 0 }
        if (originals.size !in 2..100) {
            showNotice("Select 2 to 100 available original photos to review a series.")
            return
        }
        startSeries(originals, usesCatalogueResults, photoModelFolders[PhotoModel.Faces])
    }

    fun restartSeries(withFaces: Boolean) {
        val review = seriesReview ?: return
        if (review.running || !reviewingSeries) return
        startSeries(review.photos, review.fromCatalogue, if (withFaces) photoModelFolders[PhotoModel.Faces] else null)
    }

    private fun startSeries(originals: List<Photo>, fromCatalogue: Boolean, models: Path?) {
        val review = SeriesReview(originals, fromCatalogue, models.takeIf { photoModelRuntimeReady },
            people.takeIf { it.status != null })
        seriesReview = review
        review.start(io, maskIo, previewFrames, processing)
        focusPhoto()
    }

    fun compareSeries() {
        val review = seriesReview ?: return
        if (!reviewingSeries || review.running || !canChangePhotoEdits) return
        val photos = review.comparison
        if (photos.size !in 2..maxComparisonPhotos) return
        beginCulling(photos, photos.first().id, review.fromCatalogue)
    }

    fun seriesRemainder(): Set<PhotoId> {
        val review = seriesReview ?: return emptySet()
        if (review.running || !reviewingSeries || review.fromCatalogue || usesCatalogueResults || review.group == null ||
            review.processed != review.photos.size || applyingEdits) return emptySet()
        val group = review.ranked.map { it.photo }
        if (group.none { flagOf(it) == PhotoFlag.Pick }) return emptySet()
        val candidates = group.mapTo(hashSetOf(), Photo::id)
        val copies = folderPhotos.asSequence().filter { it.id.copy != 0 }.map { it.path }.toSet()
        return photos.filter { it.id in candidates && it.path !in copies && it.editable && !it.unreadableEdits &&
            flagOf(it) != PhotoFlag.Pick && ratingOf(it) == 0 && !hasPhotoEdits(it)
        }.mapTo(linkedSetOf(), Photo::id)
    }

    fun selectSeriesRemainder() {
        val targets = seriesRemainder()
        if (targets.isEmpty()) return
        selectInGrid(photos.indexOfFirst { it.id in targets })
        marked = targets
        endSeries()
        showNotice("Selected ${targets.size} unpicked originals in the gallery. No files moved.")
    }

    fun endSeries() {
        seriesReview?.stop()
        seriesReview = null
        focusPhoto()
    }

    fun beginCulling() {
        if (!libraryVisible || !canCullSelection || cullPhotos != null) return
        val compare = photoSort.order(markedPhotos, photoMetadata)
        beginCulling(compare, selected?.id, fromCatalogue = false)
    }

    fun beginCatalogueCulling() {
        val compare = catalogue.selection
        if (!libraryVisible || catalogImporting || changingCopies || cullPhotos != null ||
            compare.size !in 2..maxComparisonPhotos || compare.any { !it.editable }) return
        beginCulling(compare, catalogue.selected?.id, fromCatalogue = true)
    }

    private fun beginCulling(compare: List<Photo>, focused: PhotoId?, fromCatalogue: Boolean) {
        val initialFocus = compare.indexOfFirst { it.id == focused }.coerceAtLeast(0)
        val generation = invalidateImage()
        clearImage()
        cullFromCatalogue = fromCatalogue
        cullPhotos = compare
        focusedCull = initialFocus
        libraryVisible = false
        message = null
        updateViewportVisibility()
        refreshViewport()
        focusPhoto()
        val existing = compare.mapNotNull { photo ->
            sessions[photo.id]?.current?.let { photo.id to it }
        }.toMap()
        previewJob = io.launch {
            for ((source, variants) in compare.groupBy { it.path }) {
                ensureActive()
                val recipes = variants.associate { it.id to runCatching { loadPhotoRecipe(it.id) } }
                val groups = variants.groupBy { photo ->
                    val edit = (existing[photo.id] ?: recipes[photo.id]?.getOrNull()?.recipe)?.edit
                    photo.format == PhotoFormat.Raw && edit?.usesLensCa == true
                }
                for ((lensCa, photos) in groups) {
                    ensureActive()
                    val loaded = runCatching { loadPhotoPreview(photos.first(), generation, lensCa = lensCa) }
                    loaded.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                    EventQueue.invokeLater {
                        if (closed || generation != imageGeneration) {
                            loaded.getOrNull()?.image?.dispose()
                            return@invokeLater
                        }
                        for (photo in photos) {
                            recipes.getValue(photo.id).onSuccess { sessionFor(photo.id, it) }.onFailure { notice = it.message }
                        }
                        cullLoads = cullLoads + ((source to lensCa) to loaded)
                        refreshViewport()
                    }
                }
            }
        }
    }

    fun focusCull(index: Int) {
        if (cullPhotos?.getOrNull(index) == null || index == focusedCull) return
        focusedCull = index
        refreshViewport()
    }

    fun useComparisonCrops(enabled: Boolean) {
        if (cullPhotos == null || useComparisonCrops == enabled) return
        viewTransform = viewport.reframeComparison(enabled)
        useComparisonCrops = enabled
        refreshViewport()
    }

    fun cullNote(photo: Photo): String? {
        val loaded = cullLoads[cullKey(photo)] ?: return "Loading preview…"
        return loaded.fold({ it.warning }, { it.message ?: "Could not load this photo." })
    }

    fun cullBadge(photo: Photo): String? {
        val loaded = cullLoads[cullKey(photo)] ?: return null
        return if (loaded.isFailure) "Unavailable" else if (loaded.getOrNull()?.image?.mode == 4) "JPEG" else null
    }

    private fun releaseCullImages(keep: PreviewImage? = null) {
        for (loaded in cullLoads.values) {
            val image = loaded.getOrNull()?.image
            if (image !== keep) image?.dispose()
        }
        cullLoads = emptyMap()
    }

    fun endCulling(photo: Photo? = null) {
        if (cullPhotos == null) return
        if (photo != null && seriesReview != null) endSeries()
        val fromCatalogue = cullFromCatalogue
        cullFromCatalogue = false
        val existingSession = photo?.let { sessions[it.id] }
        val loaded = photo?.takeIf { !fromCatalogue && existingSession != null }?.let { cullLoads[cullKey(it)]?.getOrNull() }
        val developed = loaded?.image
        cullPhotos = null
        invalidateImage()
        releaseCullImages(keep = developed)
        clearImage()
        libraryVisible = true
        updateViewportVisibility()
        message = null
        if (fromCatalogue) {
            if (photo == null) focusPhoto()
            else openCataloguePhoto(photo)
            return
        }
        if (photo != null) {
            if (ratingOf(photo) < minimumRating) minimumRating = 0
            if (!flagFilter.accepts(flagOf(photo))) flagFilter = FlagFilter.All
            if (colorFilter?.let { it != organizationOf(photo).color } == true) colorFilter = null
            if (!captureFilter.accepts(captureFor(photo))) captureFilter = CaptureMetadata()
            if (!matchesSearch(photo, photoSearch.trim())) photoSearch = ""
        }
        updateFilteredPhotos()
        val index = photos.indexOfFirst { it.id == photo?.id }
        if (index >= 0) {
            select(index)
            if (developed != null) {
                pixels = developed
                previewStamp = loaded.stamp
                session = existingSession
                message = loaded.warning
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

    fun clearGalleryFilters() {
        captureFilter = CaptureMetadata()
        clearPhotoLabelFilters()
    }

    fun clearPhotoLabelFilters() {
        minimumRating = 0
        flagFilter = FlagFilter.All
        colorFilter = null
        if (folderPhotos.isNotEmpty()) updateFilteredPhotos()
    }

    private fun matchesSearch(photo: Photo, query: String): Boolean = photo.name.contains(query, ignoreCase = true) ||
        photo.capture.matchesText(query) || organizationOf(photo).tags.any { it.contains(query, ignoreCase = true) }

    private fun updateFilteredPhotos(preferredPhoto: String? = null) {
        val selectedId = selected?.id
        val priorIndex = selectedIndex
        val query = photoSearch.trim()
        val matches = folderPhotos.filter {
            it.id == revealedPhoto || (ratingOf(it) >= minimumRating && flagFilter.accepts(flagOf(it)) &&
                (colorFilter == null || colorFilter == organizationOf(it).color) &&
                captureFilter.accepts(captureFor(it)) && matchesSearch(it, query))
        }
        photos = photoSort.order(matches, photoMetadata)
        selectedIndex = photos.indexOfFirst { it.id == selectedId }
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

    fun canStep(delta: Int): Boolean = if (copyingPhoto) adjacentSource(delta) != null
        else !cropping && cullPhotos == null && selectedIndex >= 0 && selectedIndex + delta in photos.indices

    fun showNotice(text: String) {
        notice = text
    }

    fun dismissNotice() {
        notice = null
    }

    fun revealInFileManager(path: Path) {
        io.launch(Dispatchers.IO) {
            runCatching {
                val file = path.toFile()
                val desktop = Desktop.getDesktop()
                if (Files.isDirectory(path)) desktop.open(file)
                else {
                    check(Files.isRegularFile(path)) { "The photo is offline." }
                    val revealed = desktop.isSupported(Desktop.Action.BROWSE_FILE_DIR) &&
                        runCatching { desktop.browseFileDirectory(file) }.isSuccess
                    if (!revealed) desktop.open(file.parentFile)
                }
            }.onFailure {
                EventQueue.invokeLater { if (!closed) showNotice("Could not open the location in the file manager.") }
            }
        }
    }

    fun focusPhoto() {
        photoFocusRequest++
    }

    fun step(delta: Int) {
        if (copyingPhoto) {
            adjacentSource(delta)?.let(::selectBrushPhoto)
            return
        }
        if (!canStep(delta)) return
        if (libraryVisible) selectInGrid(selectedIndex + delta) else select(selectedIndex + delta)
    }

    fun select(index: Int) {
        val photo = photos.getOrNull(index) ?: return
        if (index == selectedIndex) return
        val previousPhoto = selected
        browseDirection = if (index < selectedIndex) -1 else 1
        selectedIndex = index
        if (libraryVisible) {
            invalidateImage()
            clearImage()
            session = sessions[photo.id]
            message = null
        } else if (photo.editable && photo.path == previousPhoto?.path && pixels != null && photo.id in sessions) {
            session?.finish()
            invalidateImage()
            comparison = Comparison.Off
            cameraPixels = null
            pickingWhiteBalance = false
            viewTransform = PreviewTransform()
            session = sessions[photo.id]
            refreshViewport()
        } else {
            loadSelection(photo)
        }
    }

    private suspend fun loadPhotoPreview(
        photo: Photo,
        generation: Long,
        lensCa: Boolean = false,
    ): LoadedPhoto {
        if (photo.format != PhotoFormat.Raw) {
            val stamp = ImageSourceStamp.read(photo.path)
            return LoadedPhoto(loadPreview(photo.path, viewport.textureLimit), stamp)
        }
        return try {
            val stamp = ImageSourceStamp.read(photo.path)
            val image = previewFrames.develop(stamp, raw, generation, lensCa)
            LoadedPhoto(image, stamp)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val jpeg = photo.raster ?: throw failure
            val stamp = ImageSourceStamp.read(jpeg)
            LoadedPhoto(loadPreview(jpeg, viewport.textureLimit).copy(mode = 4), stamp, "RAW development failed. Showing the JPEG companion.")
        }
    }

    private fun neighbourTargets(): List<RawPreload> =
        listOf(1, 2, -1, 3, 4).mapNotNull { offset ->
            val photo = photos.getOrNull(selectedIndex + offset * browseDirection) ?: return@mapNotNull null
            if (!photo.editable || photo.format != PhotoFormat.Raw || photo.path == selected?.path) return@mapNotNull null
            val edit = sessions[photo.id]?.current?.edit ?: initialPhotoEdit(photo)
            RawPreload(photo.path, edit?.usesLensCa == true)
        }.distinct()

    private fun preloadNeighbours(current: DevelopedRaw?) {
        if (libraryVisible || settingsVisible || cullPhotos != null || exportProgress != null || bm3dRunning) return
        readAhead.schedule(neighbourTargets(), current)
    }

    private fun loadSelection(photo: Photo) {
        val generation = invalidateImage(photo.path)
        message = if (photo.format == PhotoFormat.Raw) "Developing RAW…" else "Loading preview…"
        clearImage()
        if (!photo.editable) {
            message = photo.recipeError ?: "This catalogue photo is unavailable."
            return
        }
        session = sessions[photo.id]
        val existingRecipe = session?.current
        val mode = processing.mode
        val loading = readAhead.loading(photo.path)
        val detail = CompletableDeferred<Unit>()
        requestDetail = detail
        previewJob = io.launch {
            val recipe = if (existingRecipe == null) runCatching { loadPhotoRecipe(photo.id) } else null
            var developed: PreviewImage? = null
            var restoredBm3d: DenoisedPreview? = null
            try {
                ensureActive()
                if (photo.catalogVersion != null) {
                    if (recipe == null) checkNotNull(catalog.load(photo.id)) { "The catalogue location changed." }
                    else checkNotNull(recipe.getOrThrow().version) { "The catalogue location changed." }
                }
                val initial = recipe?.getOrNull() ?: SavedRecipe(Recipe(), false)
                val saved = existingRecipe ?: initial.recipe
                val savedEdit = saved.edit
                val quick = if (photo.format == PhotoFormat.Raw && !savedEdit.bm3d.enabled &&
                    saved.healing == HealingRecipe.Empty && previewFrames.hasOverview(photo.path)) {
                    runCatching { ImageSourceStamp.read(photo.path) }.getOrNull()?.let {
                        previewFrames.overview(it, savedEdit.usesLensCa)
                    }
                } else null
                val preloadNow = quick != null && previewFrames.canPreloadAlongside(quick)
                if (quick != null) {
                    EventQueue.invokeLater {
                        if (closed || generation != imageGeneration) {
                            quick.dispose()
                            return@invokeLater
                        }
                        session = sessionFor(photo.id, initial)
                        overview = quick
                        message = null
                        refreshViewport()
                        if (preloadNow) preloadNeighbours(null)
                    }
                    withTimeoutOrNull(180) { detail.await() }
                }
                loading?.takeIf { it.first == savedEdit.usesLensCa }?.second?.join()
                ensureActive()
                val loaded = loadPhotoPreview(photo, generation, lensCa = savedEdit.usesLensCa)
                developed = loaded.image
                ensureActive()
                val settings = savedEdit.bm3d
                val key = settings.takeIf { it.enabled && loaded.image.supportsHealing() }
                    ?.let { Bm3dCacheKey(loaded.stamp, it, mode, (loaded.image as? DevelopedRaw)?.lensCaRequested == true) }
                val cachedBm3d = key?.takeIf { previewFrames.bm3d(it) == null }?.let(previewFrames::readBm3d)
                restoredBm3d = cachedBm3d
                check(PreviewFrameCache.stillCurrent(loaded.stamp)) { "The image source changed while loading." }
                ensureActive()
                EventQueue.invokeLater {
                    if (closed || generation != imageGeneration) {
                        loaded.image.dispose()
                        cachedBm3d?.release()
                        return@invokeLater
                    }
                    session = sessionFor(photo.id, initial)
                    if (recipe?.isFailure == true) notice = recipe.exceptionOrNull()?.message
                    overview?.dispose()
                    overview = null
                    requestDetail = null
                    pixels = loaded.image
                    previewStamp = loaded.stamp
                    if (cachedBm3d != null) {
                        previewFrames.rememberBm3d(key, cachedBm3d, persist = false)
                        cachedBm3d.release()
                    }
                    message = loaded.warning
                    refreshViewport()
                    if (!preloadNow && loaded.image is DevelopedRaw) preloadNeighbours(loaded.image)
                }
                developed = null
                restoredBm3d = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EventQueue.invokeLater {
                    if (!closed && generation == imageGeneration) {
                        overview?.dispose()
                        overview = null
                        requestDetail = null
                        message = failure.message ?: "Could not read the image."
                        refreshViewport()
                    }
                }
            } finally {
                developed?.dispose()
                restoredBm3d?.release()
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

    private fun bm3dKey(settings: Bm3dSettings) = previewStamp?.takeIf { settings.enabled }
        ?.let { Bm3dCacheKey(it, settings, processing.mode, (pixels as? DevelopedRaw)?.lensCaRequested == true) }

    private fun cachedBm3d(key: Bm3dCacheKey): DenoisedPreview? =
        shownBm3d?.takeIf { it.first == key }?.second ?: previewFrames.bm3d(key)

    private fun activeBm3d(): DenoisedPreview? = bm3dKey(edit.bm3d)?.let(::cachedBm3d)

    private fun showBm3d(key: Bm3dCacheKey, image: DenoisedPreview) {
        if (shownBm3d?.second === image || !image.retain()) return
        shownBm3d?.second?.release()
        shownBm3d = key to image
    }

    private fun displayedBm3d(): DenoisedPreview? {
        val key = bm3dKey(edit.bm3d) ?: return null
        val cached = cachedBm3d(key)
        if (cached != null) {
            if (shownBm3d?.second !== cached && System.getenv("RAPIDRAW_COMPOSE_TRACE") != null) {
                System.err.println("${key.settings.method.label} ${key.settings.strength}% preview cache selected")
            }
            showBm3d(key, cached)
            return cached
        }
        // Keep displaying the last filtered version of this source while an uncached version is prepared.
        return shownBm3d?.takeIf {
            it.first.source == key.source && it.first.settings.method == key.settings.method && it.first.lensCa == key.lensCa
        }?.second
    }

    fun applyBm3d(settings: Bm3dSettings) {
        if (!canUseBm3d || bm3dRunning || !settings.enabled) return
        if (settings.method == DenoiseMethod.Nind && (!photoModelReady(PhotoModel.Nind) || !photoModelRuntimeReady)) {
            showNotice("Install the NIND model in Settings.")
            return
        }
        val key = bm3dKey(settings) ?: return
        skippedBm3d = null
        if (cachedBm3d(key) != null) {
            session?.let { it.replace(it.current.copy(edit = it.current.edit.copy(bm3d = settings))) }
            refreshViewport()
        } else {
            startBm3d(settings, record = true)
        }
    }

    fun removeBm3d() {
        val active = session ?: return
        if (!active.current.edit.bm3d.enabled) return
        cancelBm3d()
        active.replace(active.current.copy(edit = active.current.edit.copy(bm3d = Bm3dSettings())))
        refreshViewport()
    }

    fun cancelBm3d() {
        val work = bm3dWork ?: return
        bm3dCancelling = true
        work.request.cancel()
    }

    private fun startBm3d(settings: Bm3dSettings, record: Boolean) {
        val key = bm3dKey(settings) ?: return
        val active = session ?: return
        val work = Bm3dWork(Bm3dRequest(), key, active.current.edit.bm3d)
        val generation = imageGeneration
        bm3dWork = work
        bm3dProgress = 0f
        bm3dCancelling = false
        bm3dCpuFallback = false
        notice = null
        bm3dTimer.start()
        io.launch(bm3dWorker) {
            val result = runCatching {
                val saved = previewFrames.readBm3d(key)
                val image = saved ?: work.request.compute(key.source.source, settings, viewport.textureLimit, key.mode, key.lensCa)
                if (!PreviewFrameCache.stillCurrent(key.source)) {
                    image.release()
                    error("The image source changed while denoising.")
                }
                Bm3dResult(image, fromDisk = saved != null)
            }
            EventQueue.invokeLater {
                val output = result.getOrNull()
                if (closed || bm3dWork !== work || generation != imageGeneration) {
                    output?.image?.release()
                    return@invokeLater
                }
                bm3dWork = null
                bm3dTimer.stop()
                bm3dCancelling = false
                val stillCurrent = session === active && active.current.edit.bm3d == work.previous && key == bm3dKey(settings)
                if (stillCurrent && !work.request.cancelled && output != null) {
                    previewFrames.rememberBm3d(key, output.image, persist = !output.fromDisk)
                    showBm3d(key, output.image)
                    if (record) active.replace(active.current.copy(edit = active.current.edit.copy(bm3d = settings)))
                } else {
                    if (stillCurrent) {
                        if (!record || settings == work.previous) skippedBm3d = settings
                        result.exceptionOrNull()?.takeUnless { work.request.cancelled }?.let {
                            if (settings.method == DenoiseMethod.Nind && it.message?.contains("Checksum failed") == true) {
                                photoModelFolders.remove(PhotoModel.Nind)
                                configureNind(null)
                            }
                            notice = it.message ?: "Could not denoise the photo."
                        }
                    }
                }
                output?.image?.release()
                refreshViewport()
            }
        }
    }

    private fun syncBm3d() {
        val settings = edit.bm3d
        if (skippedBm3d != settings) skippedBm3d = null
        val pending = bm3dWork
        if (pending != null) {
            if ((pending.previous != settings || pending.key.mode != processing.mode) && !pending.request.cancelled) cancelBm3d()
        } else if (settings.enabled && canUseBm3d && activeBm3d() == null && skippedBm3d != settings) {
            startBm3d(settings, record = false)
        }
    }

    fun toggleWhiteBalancePicker() {
        if (!canPickWhiteBalance) return
        exitHealing()
        stopMasks()
        pickingWhiteBalance = !pickingWhiteBalance
        if (pickingWhiteBalance) comparison = Comparison.Off
        refreshViewport()
    }

    fun beginHealing() {
        if (!canHeal || healingBrush) return
        session?.finish()
        stopMasks()
        comparison = Comparison.Off
        pickingWhiteBalance = false
        healingBrush = true
        notice = null
        refreshViewport()
    }

    fun startMask(kind: MaskKind, target: Int? = null) {
        val previous = target?.let(localMasks::getOrNull)
        if (!canMask || target == null && localMasks.size >= maximumLocalMasks ||
            target != null && (previous == null || !kind.range && previous.shape.kind != kind) ||
            kind.automatic && !automaticMaskReady(kind)) return
        cancelAutomaticMask()
        session?.finish()
        exitHealing()
        pickingWhiteBalance = false
        comparison = Comparison.Off
        selectedMask = target
        maskTool = kind
        maskCombine = null
        eraseMask = false
        showMaskOverlay = !kind.range
        automaticMaskStatus = null
        when (kind) {
            MaskKind.Subject -> prepareSubjectMask()
            MaskKind.Foreground, MaskKind.Sky -> {
                maskTool = null
                runAutomaticMask(kind, FloatArray(4))
            }
            else -> Unit
        }
        refreshViewport()
    }

    fun selectMask(index: Int) {
        if (!canMask || index !in localMasks.indices) return
        cancelAutomaticMask()
        session?.finish()
        exitHealing()
        pickingWhiteBalance = false
        comparison = Comparison.Off
        selectedMask = index
        maskTool = null
        maskCombine = null
        showMaskOverlay = true
        refreshViewport()
    }

    private fun stopMasks() {
        cancelAutomaticMask()
        selectedMask = null
        maskTool = null
        maskCombine = null
        showMaskOverlay = false
        eraseMask = false
        automaticMaskStatus = null
    }

    fun finishMasks() {
        session?.finish()
        stopMasks()
        refreshViewport()
    }

    fun toggleMaskOverlay() {
        showMaskOverlay = !showMaskOverlay
        refreshViewport()
    }

    fun resizeMaskBrush(value: Float) {
        maskRadius = value.coerceIn(0.003f, 0.20f)
        refreshViewport()
    }

    fun changeMaskBrushFeather(value: Float) {
        maskFeather = value.coerceIn(0f, 1f)
    }

    fun toggleMaskEraser() {
        eraseMask = !eraseMask
    }

    fun startMaskRefinement(operation: MaskCombine) {
        val mask = selectedMask?.let(localMasks::getOrNull) ?: return
        if (!canMask || mask.refinements.size >= maximumMaskRefinements) return
        cancelAutomaticMask()
        session?.finish()
        maskTool = MaskKind.Brush
        maskCombine = operation
        eraseMask = false
        showMaskOverlay = true
        refreshViewport()
    }

    private fun configureNind(folder: Path?) {
        val runtime = onnxRuntimePath()
        if (folder == null || runtime == null) {
            nativeImages.nind_configure(null, null, null)
            return
        }
        val webGpu = onnxWebGpuPath()
        val requested = if (Platform.isWindows() && webGpu == null) InferenceProvider.DirectMl else InferenceProvider.WebGpu
        val options = buildJsonObject {
            put("requested", requested.wireName)
            webGpu?.let { put("webgpu_library", it.toString()) }
        }
        checkNative(nativeImages.nind_configure(folder.toString(), runtime.toString(), options.toString()),
            "Could not configure NIND.")
    }

    fun downloadPhotoModel(model: PhotoModel) {
        if (photoModelDownloadJob != null || !photoModelRuntimeReady) return
        photoModelErrors.remove(model)
        photoModelDownloading = model
        photoModelProgress = ModelDownloadProgress(0, 0)
        photoModelDownloadJob = io.launch(maskIo) {
            var installed: Path? = null
            var failure: String? = null
            try {
                installed = photoModelAssets.getValue(model).download { progress ->
                    EventQueue.invokeLater { if (!closed) photoModelProgress = progress }
                }
            } catch (_: CancellationException) {
                // Downloads resume from the verified staging directory.
            } catch (error: Exception) {
                failure = error.message ?: "Could not download ${model.label} models."
            } finally {
                EventQueue.invokeLater {
                    if (!closed) {
                        installed?.let {
                            photoModelFolders[model] = it
                            if (model == PhotoModel.People) people.sync()
                            if (model == PhotoModel.Nind) {
                                configureNind(it)
                                skippedBm3d = null
                                refreshViewport()
                            }
                        }
                        failure?.let { photoModelErrors[model] = it }
                        photoModelProgress = null
                        photoModelDownloading = null
                        photoModelDownloadJob = null
                    }
                }
            }
        }
    }

    fun pausePhotoModelDownload() {
        photoModelDownloadJob?.cancel()
    }

    fun cancelAutomaticMask() {
        ++maskRequest
        val hadWork = maskJob != null || maskPreparationJob != null
        maskJob?.cancel()
        maskJob = null
        maskPreparationJob?.cancel()
        maskPreparationJob = null
        automaticMaskWork = null
        if (hadWork) releaseMaskSessionsWhenIdle()
    }

    private fun prepareSubjectMask() {
        val models = photoModelFolders[PhotoModel.Mask] ?: return
        val photo = selected ?: return
        val image = pixels ?: return
        val request = maskRequest
        maskIdleJob?.cancel()
        maskPreparationJob = io.launch(maskIo) {
            val error = try {
                currentCoroutineContext().ensureActive()
                automaticMasks.prepareSubject(models, photo.path, image)
                null
            } catch (_: CancellationException) {
                return@launch
            } catch (failure: Exception) {
                failure
            }
            EventQueue.invokeLater {
                releaseMaskSessionsWhenIdle()
                if (closed || request != maskRequest) return@invokeLater
                maskPreparationJob = null
                error?.let { reportMaskFailure(MaskKind.Subject, it) }
            }
        }
    }

    private fun reportMaskFailure(kind: MaskKind, error: Exception) {
        automaticMaskStatus = error.message ?: "Could not calculate the mask."
        if (error.message?.contains("Checksum failed") == true) photoModelFolders.remove(maskModel(kind))
    }

    private fun releaseMaskSessionsWhenIdle() {
        if (closed) return
        maskIdleJob?.cancel()
        maskIdleJob = io.launch(maskIo) {
            delay(15_000)
            automaticMasks.releaseSessions()
        }
    }

    private fun runAutomaticMask(kind: MaskKind, points: FloatArray) {
        val models = photoModelFolders[maskModel(kind)] ?: return
        val photo = selected ?: return
        val image = pixels ?: return
        val active = session ?: return
        val replace = selectedMask
        val request = ++maskRequest
        val generation = imageGeneration
        maskIdleJob?.cancel()
        automaticMaskStatus = null
        automaticMaskWork = kind
        maskJob = io.launch(maskIo) {
            val result = try {
                currentCoroutineContext().ensureActive()
                Result.success(automaticMasks.select(models, photo.path, image, kind, points))
            } catch (_: CancellationException) {
                return@launch
            } catch (error: Exception) {
                Result.failure(error)
            }
            EventQueue.invokeLater {
                releaseMaskSessionsWhenIdle()
                if (closed || request != maskRequest || generation != imageGeneration ||
                    active !== session || selected?.id != photo.id) return@invokeLater
                automaticMaskWork = null
                maskJob = null
                maskPreparationJob = null
                if (!canMask) return@invokeLater
                result.onSuccess { selection ->
                    val layers = active.current.masks.toMutableList()
                    if (replace == null) {
                        if (layers.size >= maximumLocalMasks) return@onSuccess
                        selectedMask = layers.size
                        layers += LocalMask(selection.shape)
                    } else {
                        val previous = layers.getOrNull(replace) ?: return@onSuccess
                        layers[replace] = previous.copy(shape = selection.shape)
                    }
                    active.replace(active.current.copy(masks = layers), "Select ${kind.label.lowercase(Locale.ROOT)}")
                    automaticMaskStatus = selection.provider.label + if (selection.fallback != null) " fallback" else ""
                    showMaskOverlay = true
                    refreshViewport()
                }.onFailure { error ->
                    if (error is Exception) reportMaskFailure(kind, error)
                    if (kind == MaskKind.Subject) {
                        maskTool = kind
                        refreshViewport()
                    }
                }
            }
        }
    }

    fun updateMask(preview: Boolean = false, index: Int? = selectedMask, update: (LocalMask) -> LocalMask) {
        val active = session ?: return
        if (index == null) return
        val mask = localMasks.getOrNull(index) ?: return
        val layers = localMasks.toMutableList().apply { this[index] = update(mask) }
        val recipe = active.current.copy(masks = layers)
        if (preview) {
            active.previewRecipe(recipe)
        } else {
            active.replace(recipe, "Update local mask")
        }
        refreshViewport()
    }

    fun updateMaskTolerance(kind: MaskKind, value: Float) {
        updateMask(preview = true) { mask ->
            val sample = mask.ranges[kind] ?: return@updateMask mask
            mask.copy(ranges = mask.ranges.with(kind, sample.copy(tolerance = value)))
        }
    }

    fun clearMaskRange(kind: MaskKind) {
        updateMask { it.copy(ranges = it.ranges.with(kind, null)) }
    }

    var copiedLocalMask by mutableStateOf<LocalMask?>(null)
        private set

    fun copyLocalMask(index: Int) {
        copiedLocalMask = localMasks.getOrNull(index) ?: return
    }

    fun pasteLocalMask() {
        copiedLocalMask?.let { addLocalMask(it, "Paste local mask") }
    }

    fun duplicateLocalMask(index: Int, invert: Boolean) {
        val mask = localMasks.getOrNull(index) ?: return
        addLocalMask(mask.copy(inverted = mask.inverted != invert, name = "${mask.label} copy"), "Duplicate local mask")
    }

    fun addWholeImageMask() = addLocalMask(LocalMask(MaskShape.Whole), "Add whole-image mask")

    private fun addLocalMask(mask: LocalMask, label: String) {
        val active = session ?: return
        val layers = localMasks
        if (!canMask || layers.size >= maximumLocalMasks) return
        if (layers.sumOf(LocalMask::pointCount) + mask.pointCount > maximumLocalMaskPoints) {
            notice = "This photo has reached its brush mask limit."
            return
        }
        active.replace(active.current.copy(masks = layers + mask), label)
        selectMask(layers.size)
    }

    fun removeMask(index: Int) {
        val active = session ?: return
        if (index !in localMasks.indices) return
        val previouslySelected = selectedMask
        val previousOverlay = showMaskOverlay
        active.replace(active.current.copy(masks = localMasks.filterIndexed { i, _ -> i != index }), "Remove local mask")
        stopMasks()
        selectedMask = previouslySelected?.takeUnless { it == index }?.let { if (it > index) it - 1 else it }
        showMaskOverlay = selectedMask != null && previousOverlay
        refreshViewport()
    }

    fun paintMask(points: FloatArray, displayed: Edit) {
        val kind = maskTool ?: return
        if (!canMask) return
        val image = pixels ?: return
        val active = session ?: return
        val input = if (kind == MaskKind.Subject && points.size == 4) {
            val (x1, y1, x2, y2) = points
            floatArrayOf(x1, y1, x2, y2, x1, y2, x2, y1)
        } else points
        val mapped = runCatching { mapMaskPoints(image, displayed, input) }.getOrElse {
            notice = it.message ?: "Could not add the mask geometry."
            return
        }
        if (mapped.isEmpty()) return
        if (kind == MaskKind.Subject) {
            maskTool = null
            val first = mapped.first()
            val start = if (mapped.size == 1) first else MaskPoint(mapped.minOf { it.x }, mapped.minOf { it.y })
            val end = if (mapped.size == 1) first else MaskPoint(mapped.maxOf { it.x }, mapped.maxOf { it.y })
            runAutomaticMask(kind, floatArrayOf(start.x, start.y, end.x, end.y))
            refreshViewport()
            return
        }
        val layers = localMasks.toMutableList()
        val index = selectedMask
        val previous = index?.let { layers.getOrNull(it) }
        if (kind.range) {
            val mask = previous ?: LocalMask(MaskShape.Whole)
            val sample = (mask.ranges[kind] ?: RangeSample(mapped.first())).copy(point = mapped.first())
            val updated = mask.copy(ranges = mask.ranges.with(kind, sample))
            if (index == null) {
                if (layers.size >= maximumLocalMasks) return
                selectedMask = layers.size
                layers += updated
            } else {
                layers[index] = updated
            }
            maskTool = null
            showMaskOverlay = true
            active.replace(active.current.copy(masks = layers), "Sample ${kind.label.lowercase(Locale.ROOT)}")
            refreshViewport()
            return
        }
        if (kind == MaskKind.Brush && mapped.size + layers.sumOf(LocalMask::pointCount) > maximumLocalMaskPoints) {
            notice = "This photo has reached its brush mask limit."
            return
        }
        maskCombine?.let { operation ->
            if (index == null || previous == null || previous.refinements.size >= maximumMaskRefinements) return
            val part = MaskRefinement(operation, MaskStroke(mapped, maskRadius, maskFeather, false))
            layers[index] = previous.copy(refinements = previous.refinements + part)
            active.replace(active.current.copy(masks = layers), "${operation.label} mask brush")
            if (operation == MaskCombine.Intersect || layers[index].refinements.size >= maximumMaskRefinements) {
                maskTool = null
                maskCombine = null
            }
            refreshViewport()
            return
        }
        val shape = if (kind == MaskKind.Brush) {
            val old = (previous?.shape as? MaskShape.Brush)?.strokes.orEmpty()
            if (old.size >= maximumMaskStrokes) {
                notice = "This photo has reached its brush mask limit."
                return
            }
            MaskShape.Brush(old + MaskStroke(mapped, maskRadius, maskFeather, eraseMask))
        } else {
            val start = mapped.first()
            val end = mapped.last()
            if (kotlin.math.hypot(end.x - start.x, end.y - start.y) < 0.004f) return
            MaskShape.Gradient(kind, start, end, (previous?.shape as? MaskShape.Gradient)?.feather ?: 0.5f)
        }
        if (index == null) {
            if (layers.size >= maximumLocalMasks) return
            selectedMask = layers.size
            layers += LocalMask(shape)
        } else {
            layers[index] = (previous ?: return).copy(shape = shape)
        }
        if (kind != MaskKind.Brush) maskTool = null
        active.replace(active.current.copy(masks = layers), if (index == null) "Add ${kind.label.lowercase(Locale.ROOT)}" else "Draw local mask")
        refreshViewport()
    }

    private fun cancelHealingAnalysis() {
        healingRequest++
        healingJob?.cancel()
        healingJob = null
    }

    private fun exitHealing() {
        if (healingBrush) session?.finish()
        healingBrush = false
        copyingPhoto = false
        clearBrushSource()
        cancelHealingAnalysis()
    }

    fun finishHealing() {
        exitHealing()
        refreshViewport()
    }

    fun resizeHealingBrush(radius: Float) {
        brushRadius = radius.coerceIn(0.003f, 0.04f)
        refreshViewport()
    }

    fun setPhotoBrush(copy: Boolean) {
        if (!healingBrush || copy == copyingPhoto || findingHealingSource) return
        copyingPhoto = copy
        clearBrushSource()
        notice = null
        refreshViewport()
    }

    private fun clearBrushSource(keepPreview: Boolean = false) {
        brushRequest?.cancel()
        brushRequest = null
        brushSource?.frame?.release()
        brushSource = null
        brushPhoto = null
        brushDevelopment = null
        if (!keepPreview) previewBrushSource = false
    }

    private fun eligibleSource(photo: Photo) = photo.available && photo.path != selected?.path &&
        (photo.format == PhotoFormat.Raw) == (pixels is DevelopedRaw)

    private fun adjacentSource(delta: Int): Photo? {
        val path = brushPhoto?.path
        val start = if (path == null) selectedIndex else photos.indexOfFirst { it.path == path }
            .takeIf { it >= 0 } ?: selectedIndex
        val indices = if (delta < 0) start - 1 downTo 0 else start + 1 until photos.size
        for (index in indices) {
            val photo = photos[index]
            if (photo.path != path && eligibleSource(photo)) return photo
        }
        return null
    }

    fun selectBrushPhoto(photo: Photo) {
        if (!copyingPhoto || findingHealingSource) return
        if (photo.path == selected?.path) {
            showBrushSource(false)
            return
        }
        if (!eligibleSource(photo)) {
            notice = "Choose an available photo of the same type as the target."
            return
        }
        val target = pixels ?: return
        val settings = edit
        val mode = processing.mode
        val limit = viewport.textureLimit
        clearBrushSource(keepPreview = true)
        val request = Bm3dRequest()
        brushRequest = request
        brushPhoto = photo
        brushDevelopment = settings.bm3d to settings.usesLensCa
        notice = null
        io.launch(bm3dWorker) {
            val result = runCatching { request.copySource(photo.path, target, settings, limit, mode) }
            EventQueue.invokeLater {
                if (closed || brushRequest !== request) {
                    result.getOrNull()?.release()
                    return@invokeLater
                }
                brushRequest = null
                result.onSuccess {
                    brushSource = BrushSource(photo.path.fileName.toString(), it)
                }.onFailure {
                    notice = it.message ?: "Could not load the source photo."
                }
                refreshViewport()
            }
        }
        refreshViewport()
    }

    fun showBrushSource(show: Boolean) {
        previewBrushSource = show && (brushReady || loadingBrushPhoto)
        refreshViewport()
    }

    fun adjustPhotoStroke(index: Int, placement: PhotoPlacement) {
        val active = session ?: return
        if (!healingBrush || findingHealingSource || showingBrushSource) return
        val current = active.current
        val healing = current.healing.positioned(index, current.edit.quarterTurns, placement)
        active.previewRecipe(current.copy(healing = healing))
        refreshViewport()
    }

    fun clearHealing() {
        val active = session ?: return
        cancelHealingAnalysis()
        active.replace(active.current.copy(healing = HealingRecipe.Empty), "Clear healing strokes")
        refreshViewport()
    }

    fun removeHealingStroke(index: Int) {
        val active = session ?: return
        if (!healingBrush || findingHealingSource) return
        val healing = active.current.healing.withoutStroke(index) ?: return
        active.replace(active.current.copy(healing = healing), "Remove healing stroke")
        refreshViewport()
    }

    fun paintHealingStroke(points: FloatArray, radius: Float, displayed: Edit) {
        if (!healingBrush || !canHeal || findingHealingSource) return
        val source = if (copyingPhoto) brushSource ?: return else null
        val photo = selected?.id ?: return
        val image = pixels ?: return
        val active = session ?: return
        val generation = imageGeneration
        val request = ++healingRequest
        val existing = active.current
        val task = io.launch {
            val result = runCatching {
                val stroke = planHealingStroke(image, points, radius, displayed, source)
                val healing = existing.healing.withStroke(stroke)
                if (source != null) check(localWork(healing, existing.masks).length <= 30 * 1024 * 1024) {
                    "Copied areas are too large to save. Use smaller strokes or remove an area."
                }
                healing
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || !healingBrush || generation != imageGeneration || pixels !== image ||
                    selected?.id != photo || session !== active || request != healingRequest) return@invokeLater
                healingJob = null
                result.onSuccess { healing ->
                    val current = active.current
                    val label = if (source == null) "Healing brush" else "Copy from ${source.name}"
                    active.replace(current.copy(healing = healing), label)
                    previewBrushSource = false
                    notice = null
                }.onFailure { notice = it.message ?: "Could not heal this stroke." }
                refreshViewport()
            }
        }
        healingJob = task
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

    fun importLut(photo: PhotoId, path: Path) {
        val request = ++lutRequest
        io.launch {
            val result = runCatching { Luts.importFile(path) }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                result.onSuccess { id ->
                    lutLibraryRevision++
                    if (request == lutRequest && selected?.id == photo && canCopyEdits) applyLut(id)
                }.onFailure {
                    notice = it.message ?: "Could not import LUT."
                }
            }
        }
    }

    fun selectLut(id: LutId?) {
        val photo = selected?.id ?: return
        if (!canCopyEdits) return
        val request = ++lutRequest
        if (id == null) {
            applyLut(null)
            return
        }
        io.launch {
            val result = runCatching { Luts.prepare(id) }
            EventQueue.invokeLater {
                if (closed || request != lutRequest || selected?.id != photo || !canCopyEdits) return@invokeLater
                result.onSuccess { applyLut(id) }
                    .onFailure { notice = it.message ?: "The selected LUT is unavailable." }
            }
        }
    }

    private fun applyLut(id: LutId?) {
        val lut = if (id == null) ColorLut() else edit.lut.copy(asset = id)
        changeEdit(edit.copy(lut = lut))
        finishEdit()
    }

    fun setRawProfile(profile: RawProfile) {
        val developed = pixels as? DevelopedRaw ?: return
        val active = session ?: return
        if (!canAdjust || (profile.canon && !developed.hasCanonProfiles)) return
        if (profile.matchedFrom != null && !developed.hasCameraMatch) return
        active.replace(active.current.copy(edit = edit.copy(rawProfile = profile)))
        refreshViewport()
    }

    fun setLensCorrections(selected: Int) {
        val developed = pixels as? DevelopedRaw ?: return
        val active = session ?: return
        if (!canAdjust) return
        val available = developed.lens.available
        val edit = edit.copy(lensCorrections = selected and available)
        if (comparison == Comparison.Before) comparison = Comparison.Off
        active.replace(active.current.copy(edit = edit))
        refreshViewport()
    }

    fun resetSection(section: ToolSection, title: String) {
        if (!canAdjust || cropping) return
        val before = edit
        val after = before.resetSection(section)
        if (before == after) return
        if (before.bm3d != after.bm3d) cancelBm3d()
        if (comparison == Comparison.Before) comparison = Comparison.Off
        val active = session
        if (active != null) active.replace(active.current.copy(edit = after), "Reset ${title.lowercase()}")
        else if (pattern) patternExposure = after.exposure
        refreshViewport()
    }

    fun reset() {
        if (!canResetEdits) return
        cancelBm3d()
        cancelHealingAnalysis()
        stopMasks()
        if (comparison == Comparison.Before) comparison = Comparison.Off
        if (pattern) patternExposure = 0f
        session?.let { it.replace(it.current.withoutAdjustments(), "Reset adjustments") }
        refreshViewport()
    }

    fun undo() = changeHistory(EditSession::undo)

    fun redo() = changeHistory(EditSession::redo)

    fun jumpToEdit(index: Int) = changeHistory { it.jump(index) }

    private fun changeHistory(update: (EditSession) -> Unit) {
        if (cropping) return
        val active = session ?: return
        val before = active.current
        update(active)
        val after = active.current
        if (before == after) return
        if (before.masks != after.masks) stopMasks()
        cancelHealingAnalysis()
        if ((before.edit != after.edit || before.healing != after.healing || before.masks != after.masks) &&
            comparison == Comparison.Before
        ) comparison = Comparison.Off
        if (before.edit.crop != after.edit.crop || before.edit.quarterTurns != after.edit.quarterTurns ||
            before.edit.perspective != after.edit.perspective) {
            viewTransform = PreviewTransform()
        }
        updateAfterRecipeChange(before)
        refreshViewport()
    }

    private fun updateAfterRecipeChange(before: Recipe?) {
        val after = session?.current
        if ((minimumRating > 0 && before?.rating != after?.rating) ||
            (flagFilter != FlagFilter.All && before?.flag != after?.flag) ||
            (colorFilter != null && before?.organization?.color != after?.organization?.color) ||
            (photoSearch.isNotBlank() && before?.organization?.tags != after?.organization?.tags)
        ) updateFilteredPhotos()
    }

    fun rate(stars: Int, advance: Boolean = false) {
        val active = session ?: return
        val before = selected?.id
        active.replace(active.current.copy(rating = stars))
        if (minimumRating > 0) updateFilteredPhotos()
        if (advance && stars > 0 && selected?.id == before && canStep(1)) step(1)
    }

    fun ratePhotos(paths: List<PhotoId>, stars: Int) = updatePhotoMetadata(paths) { it.copy(rating = stars) }

    fun mark(photo: Photo) {
        val path = photo.id
        marked = if (path in marked) marked.minusElement(path) else marked.plusElement(path)
    }

    fun createVirtualCopy() {
        selected?.let(::createVirtualCopy)
    }

    fun createVirtualCopy(photo: Photo) {
        if (!canCreateCopyOf(photo)) return
        val draft = sessions[photo.id]
        draft?.finish()
        val snapshot = draft?.let { SavedRecipe(it.committed, true, it.catalogVersion) }
        val generation = folderGeneration
        val lastCopy = folderPhotos.filter { it.path == photo.path }.maxOfOrNull { it.id.copy } ?: photo.id.copy
        changingCopies = true
        io.launch(sidecarIo) {
            val result = runCatching {
                check(Files.isRegularFile(photo.path)) { "Photo file is missing." }
                val saved = snapshot ?: loadPhotoRecipe(photo.id)
                val created = catalog.copy(photo.id, saved.recipe, saved.version)
                if (created != null) {
                    created.first to saved.copy(exists = true, version = created.second)
                } else {
                    var id = PhotoId(photo.path, Math.incrementExact(lastCopy))
                    while (Files.exists(id.sidecar, LinkOption.NOFOLLOW_LINKS)) {
                        id = id.copy(copy = Math.incrementExact(id.copy))
                    }
                    saveRecipe(id, saved.recipe, create = true)
                    id to saved.copy(exists = true)
                }
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                changingCopies = false
                if (result.getOrNull()?.second?.version != null) catalogue.invalidate()
                if (generation == folderGeneration) {
                    result.onSuccess { (id, saved) ->
                        notice = "Created virtual copy ${id.copy}."
                        if (photo.path.parent != folder) return@onSuccess
                        sessionFor(id, saved)
                        folderPhotos = folderPhotos + photo.copy(id = id, catalogVersion = saved.version).withSavedRecipe(saved)
                        val previous = selected?.id
                        updateFilteredPhotos()
                        if (previous == photo.id) {
                            val index = photos.indexOfFirst { it.id == id }
                            if (index >= 0) {
                                if (libraryVisible) selectInGrid(index) else {
                                    marked = emptySet()
                                    select(index)
                                }
                            }
                        }
                    }.onFailure { notice = it.message ?: "Could not create the virtual copy." }
                }
                if (afterFlush != null) savePendingEdits()
                else if (pendingSaves.isNotEmpty()) autoSaveTimer.restart()
            }
        }
    }

    data class TrashFile(val photo: Photo, val stamp: ImageSourceStamp, val companionOf: Path? = null) {
        val protectedCompanion get() = companionOf != null && (!photo.available || photo.unreadableEdits)
        fun included(includeJpegs: Boolean) = companionOf == null || includeJpegs && !protectedCompanion
    }

    suspend fun prepareTrash(targets: List<Photo>): List<TrashFile> {
        val shown = previewStamp ?: overview?.sourceStamp
        val chosen = targets.mapTo(hashSetOf(), Photo::path)
        val known = folderPhotos.associateBy(Photo::id)
        return withContext(Dispatchers.IO) {
            val folders = mutableMapOf<Path, Map<PhotoId, Photo>>()
            buildList {
                for (photo in targets) {
                    ensureActive()
                    val path = photo.path
                    check(photo.id.copy == 0 && photo.editable && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        "This original is unavailable. Reopen the folder."
                    }
                    val stamp = ImageSourceStamp.read(path)
                    check(shown?.source != path || shown == stamp) { "The displayed file changed. Reopen the folder first." }
                    add(TrashFile(photo, stamp))
                    if (photo.format != PhotoFormat.Raw) continue
                    val jpeg = photo.raster ?: (known[photo.id] ?: folders.getOrPut(path.parent) {
                        runCatching { scanPhotos(path.parent).associateBy(Photo::id) }.getOrDefault(emptyMap())
                    }[photo.id])?.raster ?: continue
                    if (!chosen.add(jpeg) || !Files.isRegularFile(jpeg, LinkOption.NOFOLLOW_LINKS)) continue
                    val jpegStamp = runCatching { ImageSourceStamp.read(jpeg) }.getOrNull() ?: continue
                    val id = PhotoId(jpeg)
                    val companion = known[id] ?: run {
                        val saved = runCatching { catalog.load(id) ?: loadSavedRecipe(id) }.getOrNull()
                        Photo(id, PhotoFormat.Jpeg, jpeg, catalogVersion = saved?.version).withSavedRecipe(saved)
                    }
                    add(TrashFile(companion, jpegStamp, path))
                }
            }
        }
    }

    fun moveToTrash(plan: List<TrashFile>, includeJpegs: Boolean, done: () -> Unit) {
        if (movingToTrash || plan.isEmpty() || !canChangePhotoEdits || exportProgress != null || afterFlush != null) return
        val targets = plan.filter { it.included(includeJpegs) }
        if (targets.any { it.photo.id.copy != 0 || it.photo.path != it.stamp.source }) return
        movingToTrash = true
        readAhead.select(null)
        flushEdits {
            if (sessions.any { (id, session) -> session.current != session.saved && targets.any { it.photo.path == id.source } }) {
                movingToTrash = false
                notice = "Save the changes to these photos before moving them to the trash."
                done()
                return@flushEdits
            }
            changingCopies = true
            val versions = targets.associate { file ->
                file.photo.id to (sessions[file.photo.id]?.catalogVersion ?: file.photo.catalogVersion)
            }
            io.launch(sidecarIo) {
                val moved = mutableSetOf<Path>()
                val result = runCatching {
                    for (file in targets) {
                        ensureActive()
                        check(PreviewFrameCache.stillCurrent(file.stamp)) {
                            "${file.photo.name} changed or is no longer available."
                        }
                        val warning = catalog.trash(file.photo.path, versions[file.photo.id])
                        moved.add(file.photo.path)
                        if (warning != null) error(warning)
                    }
                }
                EventQueue.invokeLater {
                    if (closed) return@invokeLater
                    changingCopies = false
                    movingToTrash = false
                    if (moved.isNotEmpty()) forgetTrashed(moved, plan)
                    val count = if (moved.size == 1) "1 file" else "${moved.size} files"
                    notice = result.fold(
                        { "Moved $count to the trash." },
                        { "Moved $count of ${targets.size}. ${it.message ?: "Could not move the photo to the trash."}" },
                    )
                    done()
                    if (afterFlush != null) savePendingEdits()
                    else if (pendingSaves.isNotEmpty()) autoSaveTimer.restart()
                }
            }
        }
    }

    private fun forgetTrashed(moved: Set<Path>, plan: List<TrashFile>) {
        val lostCamera = selected?.let { it.path !in moved && it.raster in moved } == true
        if (lostCamera) {
            cameraJob?.cancel()
            cameraPixels = null
            if (comparison.camera) comparison = Comparison.Off
        }
        sessions.keys.filter { it.source in moved }.forEach(sessions::remove)
        pendingSaves.removeAll { it.source in moved }
        marked = marked.filterNotTo(linkedSetOf()) { it.source in moved }
        if (selectionAnchor?.source in moved) selectionAnchor = null
        if (revealedPhoto?.source in moved) revealedPhoto = null
        val kept = folderPhotos.filterNot { it.path in moved }.map {
            if (it.raster in moved) it.copy(raster = null) else it
        }
        val companions = plan.filter { it.companionOf in moved && it.photo.path !in moved && it.photo.path.parent == folder }
        folderPhotos = (kept + companions.map(TrashFile::photo)).distinctBy(Photo::id)
        photoMetadata = photoMetadata - moved
        folderCaptureChoices = CaptureChoices.from(folderPhotos.map(::captureFor))
        updateFilteredPhotos()
        if (lostCamera) refreshViewport()
        catalogue.invalidate()
        people.sync()
        catalogue.refreshAlbums()
        if (libraryVisible) semantic.refresh()
        focusPhoto()
    }

    fun removeVirtualCopy(id: PhotoId) {
        folderPhotos.firstOrNull { it.id == id }?.let(::removeVirtualCopy)
    }

    fun removeVirtualCopy(photo: Photo) {
        if (!canRemoveCopyOf(photo)) {
            notice = "Wait for the current edit to finish before removing the copy."
            return
        }
        val id = photo.id
        val generation = folderGeneration
        val expected = sessions[id]?.catalogVersion ?: photo.catalogVersion
        changingCopies = true
        saving = true
        io.launch(sidecarIo) {
            val result = runCatching {
                if (!catalog.remove(id, expected)) Files.deleteIfExists(id.sidecar)
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                changingCopies = false
                saving = false
                result.onSuccess {
                    if (expected != null) {
                        catalogue.invalidate()
                        catalogue.refreshAlbums()
                    }
                    pendingSaves.remove(id)
                    sessions.remove(id)
                    if (folderGeneration == generation) {
                        marked = marked - id
                        if (selectionAnchor == id) selectionAnchor = null
                        folderPhotos = folderPhotos.filterNot { it.id == id }
                        updateFilteredPhotos()
                        notice = "Removed virtual copy ${id.copy}."
                    }
                }.onFailure { notice = it.message ?: "Could not remove the virtual copy." }
                if (afterFlush != null) savePendingEdits()
                else if (pendingSaves.isNotEmpty()) autoSaveTimer.restart()
            }
        }
    }

    fun save() {
        val photo = selected ?: return
        val active = session ?: return
        if (!canSave) return
        active.finish()
        saveSessions(listOf(photo.id), manual = true)
    }

    fun saveAll() {
        if (!canSaveAll) return
        session?.finish()
        saveSessions(saveAllPhotos.map { it.id }, manual = true)
    }

    fun flushEdits(onComplete: () -> Unit) {
        afterFlush = onComplete
        session?.finish()
        autoSaveTimer.stop()
        pendingSaves.addAll(sessions.filterValues { it.committed != it.saved }.keys)
        savePendingEdits()
    }

    private fun savePendingEdits() {
        if (saving || changingCopies || (afterFlush != null && applyingEdits)) return
        if (saveSessions(pendingSaves.toList(), manual = false)) return
        val complete = afterFlush
        afterFlush = null
        complete?.invoke()
    }

    private data class PhotoSave(val id: PhotoId, val session: EditSession, val recipe: Recipe, val version: CatalogVersion?)

    private fun saveSessions(paths: List<PhotoId>, manual: Boolean): Boolean {
        val snapshots = paths.mapNotNull { path ->
            val active = sessions[path] ?: return@mapNotNull null
            val recipe = active.committed
            if (recipe == active.saved) null else PhotoSave(path, active, recipe, active.catalogVersion)
        }
        pendingSaves.removeAll(paths.toSet())
        if (snapshots.isEmpty()) return false
        saving = true
        io.launch(sidecarIo) {
            val results = snapshots.map { snapshot ->
                ensureActive()
                snapshot to runCatching {
                    val version = catalog.save(snapshot.id, snapshot.recipe, snapshot.version)
                    if (version == null) saveRecipe(snapshot.id, snapshot.recipe)
                    version
                }
            }
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                saving = false
                results.forEach { (snapshot, outcome) ->
                    outcome.onSuccess { snapshot.session.markSaved(snapshot.recipe, it) }
                }
                if (results.any { (_, outcome) -> outcome.getOrNull() != null }) catalogue.invalidate()
                val problems = results.mapNotNull { (snapshot, outcome) ->
                    outcome.exceptionOrNull()?.let { "${snapshot.id.name} — ${it.message ?: "Could not save edits."}" }
                }
                if (manual || problems.isNotEmpty()) {
                    notice = when {
                        problems.isNotEmpty() -> "Saved ${results.size - problems.size} / ${results.size} photos. ${problems.first()}"
                        results.size == 1 -> "Edits saved."
                        else -> "Edits saved for ${results.size} photos."
                    }
                }
                if (afterFlush != null) savePendingEdits()
                else if (pendingSaves.isNotEmpty()) autoSaveTimer.restart()
            }
        }
        return true
    }

    fun copyEdits(selection: EditSelection) {
        editCopyGeneration++
        copiedEdits = selection
        notice = "Edits copied."
    }

    fun copyStandardEdits(photo: Photo) {
        if (!canModifyPhotos(listOf(photo))) return
        val current = sessions[photo.id]?.current?.edit
        if (current != null) {
            copyEdits(EditSelection(current, AdjustmentGroup.standard))
            return
        }
        val generation = ++editCopyGeneration
        io.launch(sidecarIo) {
            val result = runCatching { loadPhotoRecipe(photo.id).recipe.edit }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != editCopyGeneration) return@invokeLater
                result.onSuccess { copyEdits(EditSelection(it, AdjustmentGroup.standard)) }
                    .onFailure { notice = "${photo.name} — ${it.message ?: "Could not copy edits."}" }
            }
        }
    }

    suspend fun photoEditForTransfer(photo: Photo): Edit {
        return sessions[photo.id]?.current?.edit ?: withContext(sidecarIo) { loadPhotoRecipe(photo.id).recipe.edit }
    }

    fun previewPreset(photo: PhotoId, selection: EditSelection?) {
        val next = if (selection == null) {
            if (presetPreview?.first != photo) return
            null
        } else {
            if (!canPreviewPreset || selected?.id != photo) return
            photo to selection
        }
        if (presetPreview != next) {
            presetPreview = next
            refreshViewport()
        }
    }

    fun applyPreset(photo: PhotoId, name: String, selection: EditSelection) {
        val currentPhoto = selected?.takeIf { it.id == photo } ?: return
        val active = session ?: return
        if (!canPreviewPreset) return
        presetPreview = null
        applyEditSelection(currentPhoto, active, selection, "Preset · $name")
        refreshViewport()
    }

    private fun applyEditSelection(photo: Photo, active: EditSession, selection: EditSelection, label: String): Boolean {
        val next = selection.applyTo(active.current.edit, raw = photo.format == PhotoFormat.Raw)
        return commitPhotoEdit(photo, active, next, label, selection.appliesGeometry)
    }

    private fun commitPhotoEdit(photo: Photo, active: EditSession, next: Edit, label: String, resetView: Boolean): Boolean {
        val current = active.current
        if (next == current.edit) return false
        active.replace(current.copy(edit = next), label)
        if (photo.id == selected?.id) {
            session = active
            if (resetView) viewTransform = PreviewTransform()
            if (comparison == Comparison.Before) comparison = Comparison.Off
        }
        return true
    }

    fun applyEdits(selection: EditSelection, toMarked: Boolean, historyLabel: String = "Apply settings") {
        val targets = if (toMarked) folderPhotos.filter { it.id in marked } else listOfNotNull(selected)
        applyEdits(selection, targets, historyLabel)
    }

    fun applyEdits(selection: EditSelection, targets: List<Photo>, historyLabel: String = "Apply settings") {
        if (selection.selectedTools.isEmpty()) return
        editPhotos(targets, historyLabel, selection.appliesGeometry) { photo, _ ->
            { current -> selection.applyTo(current, raw = photo.format == PhotoFormat.Raw) }
        }
    }

    fun applyBatchEdit(action: BatchPhotoEdit, photos: List<Photo>) {
        if (photos.size < 2) return
        editPhotos(photos, action.label, resetView = action == BatchPhotoEdit.Straighten, showProgress = true) { photo, before ->
            prepareBatchPhotoEdit(action, photo, before)
        }
    }

    private fun editPhotos(
        targets: List<Photo>, historyLabel: String, resetView: Boolean, showProgress: Boolean = false,
        prepare: (Photo, Edit) -> (Edit) -> Edit?,
    ) {
        if (!canModifyPhotos(targets)) return
        val generation = folderGeneration
        val snapshots = targets.associateWith { sessions[it.id]?.current?.edit }
        applyingEdits = true
        notice = if (showProgress) "Applying ${historyLabel.lowercase(Locale.ROOT)} to ${targets.size} photos…" else null
        io.launch {
            val recipes = runCatching {
                snapshots.mapValues { (photo, liveEdit) ->
                    ensureActive()
                    val saved = try {
                        check(Files.isRegularFile(photo.path)) { "Photo file is missing." }
                        loadPhotoRecipe(photo.id)
                    } catch (failure: Exception) {
                        throw IllegalStateException("${photo.name} — ${failure.message ?: "Could not read edits."}", failure)
                    }
                    saved to runCatching { prepare(photo, liveEdit ?: saved.recipe.edit) }
                }
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed) return@invokeLater
                applyingEdits = false
                if (generation != folderGeneration) {
                    if (afterFlush != null) savePendingEdits()
                    return@invokeLater
                }
                recipes.onSuccess { loaded ->
                    var changed = 0
                    var skipped = 0
                    var problem: String? = null
                    for ((photo, prepared) in loaded) {
                        // Selection and edits can change while the recipes are read.
                        val (diskRecipe, result) = prepared
                        val active = sessionFor(photo.id, diskRecipe)
                        val next = result.onFailure { if (problem == null) problem = "${photo.name} — ${it.message}" }
                            .getOrNull()?.invoke(active.current.edit)
                        if (next == null) skipped++
                        else if (commitPhotoEdit(photo, active, next, historyLabel, resetView)) changed++
                    }
                    if (changed > 0) refreshViewport()
                    notice = when (changed) {
                        0 -> if (skipped > 0) "No edits applied." else "The target photos already have these settings."
                        1 -> "Applied edits to 1 photo."
                        else -> "Applied edits to $changed photos."
                    } + (if (skipped > 0) " Skipped $skipped photos." else "") + (problem?.let { " $it" }.orEmpty())
                }.onFailure { notice = it.message ?: "Could not apply edits." }
                if (afterFlush != null) savePendingEdits()
            }
        }
    }

    fun exportTo(destination: Path, options: ExportOptions, photos: List<Photo>, saveFile: Boolean = false) {
        if (!canExport(photos) || saveFile && photos.size != 1) return
        val template = ExportNameTemplate.parse(if (saveFile) ExportNameTemplate.DEFAULT else options.filenameTemplate) ?: return
        val parent = if (saveFile) destination.parent else destination
        val snapshots = photos.map { it to sessions[it.id]?.current }
        val request = ExportRequest(processing.mode)
        exportRequest = request
        lastExportDirectory = parent
        exportProgress = ExportProgress(0, snapshots.size)
        exportCancelling = false
        notice = null
        var completed = 0
        var skipped = 0
        var failure: Throwable? = null
        io.launch {
            failure = runCatching {
                require(Files.isDirectory(parent)) { "Choose an existing export folder." }
                if (saveFile) check(!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    "${destination.fileName} already exists. Choose a different name."
                }
                for ((index, entry) in snapshots.withIndex()) {
                    val (photo, cached) = entry
                    val id = photo.id
                    val source = id.source
                    ensureActive()
                    if (request.cancelled) break
                    val progress = ExportProgress(completed + skipped, snapshots.size, id.name)
                    EventQueue.invokeLater { if (!closed && exportRequest === request) exportProgress = progress }
                    val target = if (saveFile) destination else {
                        val time = if (template.needsCaptureTime) exportCaptureTime(source) else null
                        val stem = template.stem(id.exportStem, index + 1, snapshots.size, time)
                        val extension = options.format.extension
                        var candidate = destination.resolve("$stem.$extension")
                        var suffix = 1
                        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                            when (options.collision) {
                                ExportCollision.Skip -> {
                                    skipped++
                                    continue
                                }
                                ExportCollision.Stop -> error("${candidate.fileName} already exists. Stopped export.")
                                ExportCollision.Rename -> while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                                    candidate = destination.resolve("${stem}_${suffix++}.$extension")
                                }
                            }
                        }
                        candidate
                    }
                    val effective = if (cached == null || photo.catalogVersion != null) {
                        val saved = loadPhotoRecipe(id)
                        check(photo.catalogVersion == null || saved.version != null) { "The catalogue location changed." }
                        cached ?: saved.recipe
                    } else cached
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
                    completed + skipped == snapshots.size -> {
                        val summary = "Exported $completed ${options.format.name.uppercase()} file(s)."
                        if (skipped == 0) summary else "$summary Skipped $skipped existing file(s)."
                    }
                    request.cancelled -> "Export cancelled after ${completed + skipped} / ${snapshots.size} photos."
                    else -> (failure ?: cause)?.message ?: "Export failed after ${completed + skipped} / ${snapshots.size} photos."
                }
                syncBm3d()
            }
        }
    }

    fun cancelExport() {
        val request = exportRequest ?: return
        exportCancelling = true
        request.cancel()
    }

    fun selectGrid(grid: CompositionGrid) {
        if (compositionGrid == grid || drawingPerspective) return
        if (cropping) cropGrid = grid else previewGrid = grid
        refreshViewport()
    }

    fun toggleClipping() {
        clipping = !clipping
        refreshViewport()
    }

    fun setZoom(zoom: Float) {
        changeView(PreviewTransform(zoom))
    }

    fun preparePreviewContext(): Boolean {
        when {
            pickingWhiteBalance -> toggleWhiteBalancePicker()
            healingBrush -> finishHealing()
            maskTool != null -> finishMasks()
            drawingPerspective -> cancelPerspectiveGuides()
            drawingHorizon -> toggleHorizon()
            else -> return !pattern && !cropping && !photoFullscreen && cullPhotos == null && canZoom
        }
        return false
    }

    fun changeView(transform: PreviewTransform) {
        if (transform.zoom > 0f) requestDetail?.complete(Unit)
        if (photoFullscreen) {
            fullscreenTransform = transform
            refreshViewport()
            return
        }
        if ((!canZoom && !canZoomCull) || viewTransform == transform) return
        viewTransform = transform
        refreshViewport()
    }

    fun toggleBeforeAfter() {
        selectComparison(if (comparison != Comparison.Off && !comparison.camera) Comparison.Off else lastBeforeComparison)
    }

    fun selectComparison(view: Comparison) {
        if (!canCompare || (view.camera && !hasCameraComparison) || comparison == view) return
        if (view != Comparison.Off && !view.camera) lastBeforeComparison = view
        exitHealing()
        stopMasks()
        comparison = view
        pickingWhiteBalance = false
        refreshViewport()
        if (!view.camera || cameraPixels != null || cameraJob?.isActive == true) return
        val jpeg = selected?.raster ?: return
        val generation = imageGeneration
        cameraJob = io.launch {
            val result = runCatching { loadPreview(jpeg, viewport.textureLimit) }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || generation != imageGeneration || selected?.raster != jpeg) return@invokeLater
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

    private fun initialCropAspect(): CropAspect =
        if (edit.crop == Crop() && edit.cropAspect == CropAspect.Free) CropAspect.Original else edit.cropAspect

    fun beginCrop() {
        if (!canAdjust || session == null || cropping || applyingEdits) return
        exitHealing()
        stopMasks()
        pickingWhiteBalance = false
        comparison = Comparison.Off
        replaceCropDraft(edit.cropDraft().copy(aspect = initialCropAspect()))
        refreshViewport()
    }

    fun rotate(turns: Int) {
        val crop = cropDraft ?: return
        replaceCropDraft(crop.copy(turns = (crop.turns + turns).mod(4)))
        refreshViewport()
    }

    fun rotateFromShortcut(turns: Int) {
        if (cropping) {
            rotate(turns)
            return
        }
        if (!canAdjust || session == null) return
        changeEdit(edit.copy(quarterTurns = (edit.quarterTurns + turns).mod(4)))
        finishEdit()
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
        replaceCropDraft(draft.copy(crop = bounded, aspect = aspect.oriented(draft.turns)))
        refreshViewport()
    }

    fun cropImageDimensions(): Pair<Int, Int>? {
        val image = pixels ?: return null
        val turns = cropDraft?.turns ?: return null
        return if (turns % 2 == 0) image.sourceWidth to image.sourceHeight else image.sourceHeight to image.sourceWidth
    }

    fun cropPixelDimensions(): Pair<Int, Int>? {
        val draft = cropDraft ?: return null
        val (width, height) = cropImageDimensions() ?: return null
        val crop = draft.crop.oriented(draft.turns)
        return (width * crop.width).roundToInt() to (height * crop.height).roundToInt()
    }

    fun isValidCropSize(width: Int, height: Int): Boolean {
        val (imageWidth, imageHeight) = cropImageDimensions() ?: return false
        return width in ((imageWidth + 99) / 100)..imageWidth && height in ((imageHeight + 99) / 100)..imageHeight
    }

    fun changeCropDimensions(width: Int, height: Int) {
        val draft = cropDraft ?: return
        val (imageWidth, imageHeight) = cropImageDimensions() ?: return
        if (!isValidCropSize(width, height)) return
        val old = draft.crop.oriented(draft.turns)
        val spanX = width.toFloat() / imageWidth
        val spanY = height.toFloat() / imageHeight
        val left = ((old.left + old.right - spanX) / 2).coerceIn(0f, 1f - spanX)
        val top = ((old.top + old.bottom - spanY) / 2).coerceIn(0f, 1f - spanY)
        val crop = Crop(left, top, left + spanX, top + spanY).unrotated(draft.turns)
        val aspect = CropAspect.custom(width.toString(), height.toString())?.oriented(draft.turns) ?: CropAspect.Free
        replaceCropDraft(draft.copy(crop = crop, aspect = aspect))
        refreshViewport()
    }

    fun toggleHorizon() {
        if (!cropping) return
        cancelStraightenAnalysis()
        drawingHorizon = !drawingHorizon
        horizonLine = null
        refreshViewport()
    }

    fun beginPerspective() {
        val draft = cropDraft ?: return
        cancelStraightenAnalysis()
        drawingHorizon = false
        horizonLine = null
        perspectiveGuides = draft.perspective
        activeGuide = null
        guideDirection = GuideDirection.Vertical
        drawingPerspective = true
        refreshViewport()
    }

    fun selectGuideDirection(direction: GuideDirection) {
        guideDirection = direction
    }

    private fun withGuide(guide: PerspectiveGuide): List<PerspectiveGuide> {
        val matching = perspectiveGuides.indices.filter { perspectiveGuides[it].direction == guide.direction }
        return if (matching.size < 2) perspectiveGuides + guide
        else perspectiveGuides.filterIndexed { index, _ -> index != matching.first() } + guide
    }

    fun updatePerspectiveLine(line: HorizonLine?, finish: Boolean) {
        val draft = cropDraft ?: return
        if (!drawingPerspective) return
        cancelPerspectiveAnalysis()
        val guide = line?.let { PerspectiveGuide(guideDirection.unrotated(draft.turns), it.unrotated(draft.turns)) }
        if (finish) {
            activeGuide = null
            if (guide != null) {
                if (guideDirection.accepts(line, imageAspect(draft.turns) ?: return)) {
                    perspectiveGuides = withGuide(guide)
                    notice = null
                } else notice = "Draw a longer line along a ${guideDirection.label.lowercase()} edge."
            }
        } else activeGuide = guide
        refreshViewport()
    }

    fun removePerspectiveGuide(clear: Boolean) {
        cancelPerspectiveAnalysis()
        activeGuide = null
        perspectiveGuides = if (clear) emptyList() else perspectiveGuides.dropLast(1)
        notice = null
        refreshViewport()
    }

    private fun cancelPerspectiveAnalysis() {
        perspectiveJob?.cancel()
        perspectiveJob = null
    }

    private fun clearPerspectiveMode() {
        cancelPerspectiveAnalysis()
        perspectiveGuides = emptyList()
        activeGuide = null
        drawingPerspective = false
        notice = null
    }

    fun cancelPerspectiveGuides() {
        clearPerspectiveMode()
        refreshViewport()
    }

    fun previewPerspective() {
        val draft = cropDraft ?: return
        val image = pixels ?: return
        if (!drawingPerspective || solvingPerspective) return
        val guides = perspectiveGuides
        if (guides.isEmpty()) {
            replaceCropDraft(draft.copy(perspective = emptyList()))
            cancelPerspectiveGuides()
            return
        }
        if (guides.size < 2) {
            notice = "Draw at least two guides."
            return
        }
        perspectiveJob = io.launch {
            val request = coroutineContext[Job]
            val result = runCatching { guidedPerspectiveCrop(guides, image.sourceWidth, image.sourceHeight) }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || perspectiveJob !== request) return@invokeLater
                perspectiveJob = null
                if (cropDraft !== draft || pixels !== image) return@invokeLater
                result.onSuccess { bounds ->
                    val crop = bounds?.let(draft.crop::fitInside)
                    if (crop == null || crop.width < .012f || crop.height < .012f) {
                        notice = "These guides do not produce a usable perspective correction."
                    } else {
                        replaceCropDraft(draft.copy(crop = crop, angle = 0f, perspective = guides))
                        cancelPerspectiveGuides()
                    }
                }.onFailure { notice = it.message ?: "Could not solve the perspective guides." }
            }
        }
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
                pixels?.let { image ->
                    runCatching { leveledDraft(draft, image, angle) }.onSuccess(::replaceCropDraft)
                        .onFailure { notice = it.message }
                }
            }
            drawingHorizon = false
            horizonLine = null
        } else {
            horizonLine = line
        }
        refreshViewport()
    }

    fun autoStraighten() {
        val draft = cropDraft ?: return
        val image = pixels ?: return
        if (straightening) return
        val lensEdit = edit
        drawingHorizon = false
        horizonLine = null
        notice = null
        refreshViewport()
        straightenJob = io.launch {
            val request = coroutineContext[Job]
            val result = runCatching {
                autoStraightenedDraft(draft, image, lensEdit)
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || straightenJob !== request) return@invokeLater
                straightenJob = null
                if (cropDraft !== draft || pixels !== image) return@invokeLater
                result.onSuccess { leveled ->
                    if (leveled == null) {
                        notice = "No reliable lines found for automatic straightening."
                    } else {
                        replaceCropDraft(leveled)
                        refreshViewport()
                    }
                }.onFailure { notice = it.message ?: "Could not analyze straight lines." }
            }
        }
    }

    private fun cancelStraightenAnalysis() {
        straightenJob?.cancel()
        straightenJob = null
    }

    private fun replaceCropDraft(draft: CropDraft?) {
        cancelStraightenAnalysis()
        if (draft == null && drawingPerspective) clearPerspectiveMode()
        cropDraft = draft
    }

    fun straighten(angle: Float) {
        val crop = cropDraft ?: return
        replaceCropDraft(crop.copy(angle = angle))
        refreshViewport()
    }

    fun updateCrop(crop: Crop) {
        val draft = cropDraft ?: return
        if (crop == draft.crop || crop.width < 0.01f || crop.height < 0.01f) return
        replaceCropDraft(draft.copy(crop = crop))
        refreshViewport()
    }

    fun cancelCrop() {
        if (!cropping) return
        replaceCropDraft(null)
        drawingHorizon = false
        horizonLine = null
        refreshViewport()
    }

    fun applyCrop() {
        if (drawingPerspective) {
            previewPerspective()
            return
        }
        val active = session ?: return
        val draft = cropDraft ?: return
        val committed = if (draft.crop == edit.crop && draft.aspect == initialCropAspect()) {
            draft.copy(aspect = edit.cropAspect)
        } else draft
        val updated = committed.applyTo(edit)
        if (updated != edit) {
            active.replace(active.current.copy(edit = updated))
            viewTransform = PreviewTransform()
        }
        replaceCropDraft(null)
        drawingHorizon = false
        horizonLine = null
        refreshViewport()
    }

    fun refreshViewport() {
        val photo = selected
        overview?.let { quick ->
            viewport.update(ViewportState(
                image = quick, photo = photo?.id, edit = edit, masks = localMasks,
                transform = if (photoFullscreen) fullscreenTransform else viewTransform,
                grid = compositionGrid, clipping = clipping, photoFullscreen = photoFullscreen,
            ))
            return
        }
        val preset = presetPreview?.takeIf { it.first == photo?.id && canPreviewPreset && !photoFullscreen }?.second
        val recipe = preset?.applyTo(edit, raw = photo?.format == PhotoFormat.Raw) ?: edit
        if (brushDevelopment != null && brushDevelopment != (recipe.bm3d to recipe.usesLensCa)) {
            cancelHealingAnalysis()
            clearBrushSource()
        }
        if (cullPhotos == null && !syncLensCaDevelopment(recipe.usesLensCa)) return
        syncBm3d()
        val denoised = displayedBm3d()
        if (photoFullscreen) {
            viewport.update(ViewportState(
                image = pixels, denoised = denoised, photo = selected?.id, edit = edit, pattern = pattern,
                healing = session?.current?.healing ?: HealingRecipe.Empty, masks = localMasks,
                transform = fullscreenTransform, photoFullscreen = true,
            ))
            return
        }
        cullPhotos?.let { photos ->
            val previews = photos.map { photo ->
                CullPreview(photo.id, cullLoads[cullKey(photo)]?.getOrNull()?.image, sessions[photo.id]?.current ?: Recipe())
            }
            viewport.update(ViewportState(transform = viewTransform, cull = CullView(imageGeneration, previews, focusedCull, useComparisonCrops)))
            return
        }
        val draft = cropDraft
        val active = if (draft == null) recipe else draft.applyTo(recipe)
        val shownComparison = comparison.takeUnless { cameraLoading || draft != null || preset != null } ?: Comparison.Off
        val fitPreview = draft != null || preset?.appliesGeometry == true
        val sourcePreview = brushSource?.frame?.takeIf { showingBrushSource }
        viewport.update(ViewportState(
            image = pixels,
            denoised = sourcePreview ?: denoised,
            photo = selected?.id,
            pattern = pattern,
            edit = active,
            healing = if (sourcePreview != null) HealingRecipe.Empty else session?.current?.healing ?: HealingRecipe.Empty,
            masks = localMasks,
            selectedScopeMask = selectedMask,
            maskOverlay = selectedMask?.takeIf { showMaskOverlay && !shownComparison.camera && shownComparison == Comparison.Off },
            maskDrawing = maskTool,
            brushRadius = if (maskTool == MaskKind.Brush) maskRadius else brushRadius.takeIf { healingBrush },
            findingHealingSource = findingHealingSource || copyingPhoto && !brushReady,
            grid = if (drawingPerspective) CompositionGrid.None else compositionGrid,
            clipping = clipping,
            transform = if (fitPreview) PreviewTransform() else viewTransform,
            cropping = draft != null,
            cropImageAspect = draft?.let { imageAspect(it.turns) },
            drawingHorizon = drawingHorizon,
            horizon = horizonLine,
            drawingPerspective = drawingPerspective,
            perspectiveOverlay = if (drawingPerspective) activeGuide?.let(::withGuide) ?: perspectiveGuides else emptyList(),
            pickingWhiteBalance = pickingWhiteBalance,
            comparison = shownComparison,
            camera = cameraPixels,
            splitPosition = splitPosition,
        ))
    }

    fun close() {
        closed = true
        seriesReview?.stop()
        people.close()
        catalogue.close()
        autoSaveTimer.stop()
        exportRequest?.cancel()
        invalidateImage()
        io.cancel()
        thread(name = "close-automatic-masks", isDaemon = true) { automaticMasks.close() }
        editedThumbnails.close()
        previewFrames.close()
        releaseCullImages()
        pixels?.dispose()
        pixels = null
    }
}

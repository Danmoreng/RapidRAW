package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

internal enum class ToolSection(val label: String, val page: AdjustmentPage) {
    Masks("Local masks", AdjustmentPage.Masks), Basic("Basic", AdjustmentPage.Light),
    Monochrome("Black & white", AdjustmentPage.Color), Curves("Curves", AdjustmentPage.Color),
    Mixer("Color mixer", AdjustmentPage.Color), Grading("Color grading", AdjustmentPage.Color),
    Lut("LUT", AdjustmentPage.Color), Lens("Lens correction", AdjustmentPage.Optics),
    Bm3d("BM3D noise reduction", AdjustmentPage.Detail),
    ChromaticAberration("Chromatic aberration", AdjustmentPage.Optics), Defringe("Defringe", AdjustmentPage.Optics);

    companion object {
        val defaults = setOf(Basic)
    }
}

internal enum class AdjustmentPage(val label: String) {
    Light("Light"), Color("Color"), Detail("Detail"), Optics("Optics"), Masks("Masks"),
}

internal enum class DockPanel(val label: String) {
    Library("library"), Adjustments("adjustments"), Filmstrip("filmstrip"),
}

internal enum class LibraryPage(val label: String) { Sources("Sources"), Info("Info"), Export("Export") }

internal enum class GalleryThumbnailSize(val label: String, val width: Int, val height: Int) {
    Small("Small thumbnails", 120, 93),
    Medium("Medium thumbnails", 178, 130),
    Large("Large thumbnails", 255, 190),
}

internal val filmstripHeightRange = 64f..240f

internal data class WorkspaceLayout(
    val libraryWidth: Float? = null,
    val adjustmentWidth: Float? = null,
    val filmstripHeight: Float = 87f,
    val hiddenDocks: Set<DockPanel> = emptySet(),
    val expanded: Set<ToolSection> = ToolSection.defaults,
    val curveChannel: CurveChannel = CurveChannel.Master,
    val mixerColor: MixerColor = MixerColor.Red,
    val windowWidth: Int = 1360,
    val windowHeight: Int = 850,
    val maximized: Boolean = false,
    val folder: Path? = null,
    val photo: String? = null,
    val sources: List<Path> = emptyList(),
    val catalogueTreeOpen: Boolean = true,
    val expandedFolders: Map<Path, Boolean> = emptyMap(),
    val pinnedFolders: Set<Path> = emptySet(),
    val sourceTreeAnchor: Path? = null,
    val sourceTreeOffset: Int = 0,
    val libraryPage: LibraryPage = LibraryPage.Sources,
    val photoTable: Boolean = false,
    val galleryThumbnailSize: GalleryThumbnailSize = GalleryThumbnailSize.Medium,
    val adjustmentPage: AdjustmentPage = AdjustmentPage.Light,
    val soloAdjustmentGroups: Boolean = false,
    val showEditedBadges: Boolean = true,
    val showFilmstripNames: Boolean = false,
    val advanceAfterRating: Boolean = false,
) {
    fun withSource(path: Path): WorkspaceLayout {
        val source = path.toAbsolutePath().normalize()
        if (sources.any { source.startsWith(it) }) return this
        return copy(sources = sources + listOf(source))
    }

    companion object {
        private val defaultPath: Path get() = composeConfigDirectory.resolve("workspace.properties")
        private val path: Path get() = catalogDirectory.resolve("workspace.properties")

        fun load(): WorkspaceLayout = runCatching {
            val selected = path
            if (selected == defaultPath || Files.isRegularFile(selected)) {
                load(selected)
            } else if (Files.isRegularFile(defaultPath)) {
                load(defaultPath).copy(folder = null, photo = null, sources = emptyList(),
                    expandedFolders = emptyMap(), pinnedFolders = emptySet(), sourceTreeAnchor = null, sourceTreeOffset = 0)
            } else WorkspaceLayout()
        }.getOrDefault(WorkspaceLayout())

        private fun load(source: Path): WorkspaceLayout {
            val values = Properties()
            Files.newInputStream(source).use(values::load)
            val defaults = WorkspaceLayout()
            fun width(key: String) = values.getProperty(key)?.toFloatOrNull()?.takeIf { it in 100f..10000f }
            fun path(key: String): Path? = values.getProperty(key)?.let {
                runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull()
            }
            val folder = path("folder")
            val sourceCount = values.getProperty("sourceCount")?.toIntOrNull()?.coerceIn(0, values.size)
            fun indices(key: String) = 0 until (values.getProperty(key)?.toIntOrNull()?.coerceIn(0, values.size) ?: 0)
            val sources = if (sourceCount == null) listOfNotNull(folder)
                else (0 until sourceCount).mapNotNull { path("source.$it") }.distinct()
            return WorkspaceLayout(
                libraryWidth = width("libraryWidthDp"),
                adjustmentWidth = width("adjustmentWidthDp"),
                filmstripHeight = values.getProperty("filmstripHeightDp")?.toFloatOrNull()
                    ?.takeIf { it in filmstripHeightRange } ?: defaults.filmstripHeight,
                hiddenDocks = values.getProperty("hiddenDocks")?.split(',')?.let { names ->
                    DockPanel.entries.filter { it.name in names }.toSet()
                }.orEmpty(),
                expanded = values.getProperty("tools")?.split(',')?.let { names ->
                    ToolSection.entries.filter { it.name in names }.toSet()
                } ?: defaults.expanded,
                curveChannel = CurveChannel.entries.find { it.name == values.getProperty("curveChannel") } ?: defaults.curveChannel,
                mixerColor = MixerColor.entries.find { it.name == values.getProperty("mixerColor") } ?: defaults.mixerColor,
                windowWidth = values.getProperty("windowWidth")?.toIntOrNull()?.coerceIn(1, 20000) ?: defaults.windowWidth,
                windowHeight = values.getProperty("windowHeight")?.toIntOrNull()?.coerceIn(1, 20000) ?: defaults.windowHeight,
                maximized = values.getProperty("maximized") == "true",
                folder = folder,
                photo = values.getProperty("photo"),
                sources = sources,
                catalogueTreeOpen = values.getProperty("catalogueTreeOpen")?.toBooleanStrictOrNull() ?: true,
                expandedFolders = indices("expandedFolderCount").mapNotNull { index ->
                    val folderPath = path("expandedFolder.$index") ?: return@mapNotNull null
                    folderPath to (values.getProperty("folderOpen.$index") == "true")
                }.toMap(),
                pinnedFolders = indices("pinnedFolderCount").mapNotNull { path("pinnedFolder.$it") }.toSet(),
                sourceTreeAnchor = path("sourceTreeAnchor"),
                sourceTreeOffset = values.getProperty("sourceTreeOffset")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                libraryPage = LibraryPage.entries.find { it.name == values.getProperty("libraryPage") }
                    ?: defaults.libraryPage,
                photoTable = values.getProperty("photoTable") == "true",
                galleryThumbnailSize = GalleryThumbnailSize.entries.find { it.name == values.getProperty("galleryThumbnailSize") }
                    ?: defaults.galleryThumbnailSize,
                adjustmentPage = AdjustmentPage.entries.find { it.name == values.getProperty("adjustmentPage") }
                    ?: defaults.adjustmentPage,
                soloAdjustmentGroups = values.getProperty("soloAdjustmentGroups") == "true",
                showEditedBadges = values.getProperty("showEditedBadges")?.toBooleanStrictOrNull() ?: defaults.showEditedBadges,
                showFilmstripNames = values.getProperty("showFilmstripNames") == "true",
                advanceAfterRating = values.getProperty("advanceAfterRating") == "true",
            )
        }
    }

    fun save() {
        val destination = path
        val values = Properties().apply {
            libraryWidth?.let { setProperty("libraryWidthDp", it.toString()) }
            adjustmentWidth?.let { setProperty("adjustmentWidthDp", it.toString()) }
            setProperty("filmstripHeightDp", filmstripHeight.toString())
            setProperty("hiddenDocks", hiddenDocks.joinToString(",") { it.name })
            setProperty("tools", expanded.joinToString(",") { it.name })
            setProperty("curveChannel", curveChannel.name)
            setProperty("mixerColor", mixerColor.name)
            setProperty("windowWidth", windowWidth.toString())
            setProperty("windowHeight", windowHeight.toString())
            setProperty("maximized", maximized.toString())
            folder?.let { setProperty("folder", it.toString()) }
            photo?.let { setProperty("photo", it) }
            setProperty("sourceCount", sources.size.toString())
            for ((index, source) in sources.withIndex()) setProperty("source.$index", source.toString())
            setProperty("catalogueTreeOpen", catalogueTreeOpen.toString())
            setProperty("expandedFolderCount", expandedFolders.size.toString())
            expandedFolders.entries.forEachIndexed { index, (folder, open) ->
                setProperty("expandedFolder.$index", folder.toString())
                setProperty("folderOpen.$index", open.toString())
            }
            setProperty("pinnedFolderCount", pinnedFolders.size.toString())
            pinnedFolders.forEachIndexed { index, folder -> setProperty("pinnedFolder.$index", folder.toString()) }
            sourceTreeAnchor?.let { setProperty("sourceTreeAnchor", it.toString()) }
            setProperty("sourceTreeOffset", sourceTreeOffset.toString())
            setProperty("libraryPage", libraryPage.name)
            setProperty("photoTable", photoTable.toString())
            setProperty("galleryThumbnailSize", galleryThumbnailSize.name)
            setProperty("adjustmentPage", adjustmentPage.name)
            setProperty("soloAdjustmentGroups", soloAdjustmentGroups.toString())
            setProperty("showEditedBadges", showEditedBadges.toString())
            setProperty("showFilmstripNames", showFilmstripNames.toString())
            setProperty("advanceAfterRating", advanceAfterRating.toString())
        }
        writeProperties(destination, values, "RapidRAW Compose workspace")
    }
}

internal class WorkspaceUi(initial: WorkspaceLayout) {
    var layout by mutableStateOf(initial)
        private set
    var masksRequest by mutableIntStateOf(0)
        private set
    var sourceQuery by mutableStateOf("")
    var showExif by mutableStateOf(false)
    var browsePresets by mutableStateOf(false)
        private set

    fun togglePresets() {
        update { copy(hiddenDocks = hiddenDocks - DockPanel.Adjustments) }
        browsePresets = !browsePresets
    }

    fun closePresets() {
        browsePresets = false
    }

    fun revealLibrary() = update { copy(hiddenDocks = hiddenDocks - DockPanel.Library) }

    fun update(transform: WorkspaceLayout.() -> WorkspaceLayout) {
        layout = layout.transform()
    }

    fun addSource(path: Path) = update { withSource(path) }

    fun removeSource(path: Path) = update {
        copy(sources = sources.filterNot { it == path }, pinnedFolders = pinnedFolders.filterNot { it.startsWith(path) }.toSet(),
            expandedFolders = expandedFolders.filterKeys { !it.startsWith(path) })
    }

    fun togglePinnedFolder(path: Path) = update {
        copy(pinnedFolders = if (path in pinnedFolders) pinnedFolders.minusElement(path) else pinnedFolders.plusElement(path))
    }

    fun toggle(section: ToolSection) {
        update {
            val next = when {
                section in expanded -> expanded - section
                soloAdjustmentGroups -> expanded.filterNot { it.page == section.page }.toSet() + section
                else -> expanded + section
            }
            copy(expanded = next)
        }
    }

    fun showMasks() {
        closePresets()
        update {
            copy(hiddenDocks = hiddenDocks - DockPanel.Adjustments, expanded = expanded + ToolSection.Masks,
                adjustmentPage = AdjustmentPage.Masks)
        }
        masksRequest++
    }

    fun toggleDock(panel: DockPanel) {
        update { copy(hiddenDocks = if (panel in hiddenDocks) hiddenDocks - panel else hiddenDocks + panel) }
    }
}

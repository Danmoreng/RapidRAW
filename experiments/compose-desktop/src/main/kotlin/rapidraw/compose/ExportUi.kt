package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container
import java.nio.file.FileAlreadyExistsException
import java.time.LocalDateTime
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class PixelSize(val width: Int, val height: Int) {
    val label: String get() = "$width × $height px"
}

internal class ExportUi(private val workspace: WorkspaceUi) {
    var options by mutableStateOf(ExportOptions())
    var size by mutableStateOf("")
    var targets by mutableStateOf<List<Photo>?>(null)
        private set
    private var previousPage = LibraryPage.Sources

    fun open(photos: List<Photo>? = null) {
        targets = photos
        if (workspace.layout.libraryPage != LibraryPage.Export) previousPage = workspace.layout.libraryPage
        workspace.update { copy(libraryPage = LibraryPage.Export, hiddenDocks = hiddenDocks - DockPanel.Library) }
    }

    fun selectPage(page: LibraryPage) {
        if (page == LibraryPage.Export) open()
        else {
            targets = null
            workspace.update { copy(libraryPage = page) }
        }
    }

    fun close() = selectPage(previousPage)
}

@Composable
internal fun ExportPanel(
    state: EditorState, export: ExportUi, viewport: Container, modifier: Modifier,
    chooseDestination: (List<Photo>, ExportOptions) -> Unit,
) {
    val photos = state.cullPhotos ?: export.targets ?: state.exportTargets()
    val count = photos.size
    val exampleSource = photos.firstOrNull()?.id
    val batch = count > 1
    val scope = rememberCoroutineScope()
    var presets by remember { mutableStateOf(emptyList<String>()) }
    var presetName by remember { mutableStateOf<String?>(null) }
    var presetsOpen by remember { mutableStateOf(false) }
    var tokensOpen by remember { mutableStateOf(false) }
    var metadataOpen by remember { mutableStateOf(false) }
    var colorSpaceOpen by remember { mutableStateOf(false) }
    var collisionsOpen by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var presetMessage by remember { mutableStateOf<String?>(null) }
    var captureTime by remember { mutableStateOf<LocalDateTime?>(null) }
    val options = export.options
    val edge = export.size.toIntOrNull()
    val validSize = export.size.isEmpty() || (edge != null && edge > 0)
    val template = ExportNameTemplate.parse(options.filenameTemplate)
    val valid = validSize && (!batch || template != null)
    val current = options.copy(longestEdge = edge ?: 0)
    val dimensions by produceState(emptyMap<java.nio.file.Path, PixelSize>(), photos) {
        value = state.exportSourceDimensions(photos)
    }

    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { ExportPresets.names() } }
            .onSuccess { presets = it }
            .onFailure { presetMessage = "Could not read export presets." }
    }
    val needsCaptureTime = batch && template?.needsCaptureTime == true
    LaunchedEffect(exampleSource, needsCaptureTime) {
        captureTime = if (exampleSource != null && needsCaptureTime) {
            runCatching { withContext(Dispatchers.IO) { exportCaptureTime(exampleSource.source) } }.getOrNull()
        } else null
    }

    Column(modifier.verticalScroll(rememberScrollState()).padding(end = 3.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PanelTitle(if (count == 1) "Export photo" else "Export $count photos")
        state.exportProgress?.let { progress ->
            Detail(if (state.exportCancelling) "Cancelling export…" else "${progress.completed} / ${progress.total} photos")
            if (progress.total > 1) progress.current?.let { Detail(it) }
            LinearProgressIndicator(progress = { progress.completed.toFloat() / progress.total }, modifier = Modifier.fillMaxWidth())
            Action("Cancel export", state::cancelExport, enabled = !state.exportCancelling)
        }
        if (count > 0) {
            if (!batch) Detail(photos.single().name)
            val format = options.format.label
            val sizes = if (validSize) photos.map { photo ->
                state.exportDimensions(photo, current.longestEdge, dimensions[photo.path])
            }.distinct() else emptyList()
            val size = when {
                !validSize -> null
                sizes.size in 1..3 && null !in sizes -> sizes.filterNotNull().joinToString(" / ", transform = PixelSize::label)
                current.longestEdge > 0 -> "Up to ${current.longestEdge} px on the longest edge"
                else -> "Original size"
            }
            Detail(listOfNotNull(format, size).joinToString(" · "))
        } else Detail("Select photos to export.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Box {
                Action("Presets ▾", { presetsOpen = true }, enabled = presets.isNotEmpty() && !working)
                EditorDropdown(presetsOpen, { presetsOpen = false }, viewport, Modifier.widthIn(min = 145.dp)) {
                    for (name in presets) EditorDropdownItem(name, selected = false) {
                        presetsOpen = false
                        working = true
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { ExportPresets.load(name) } }
                                .onSuccess { saved ->
                                    export.options = saved
                                    export.size = saved.longestEdge.takeIf { it > 0 }?.toString().orEmpty()
                                    presetMessage = null
                                }.onFailure { presetMessage = it.message ?: "Could not load export preset." }
                            working = false
                        }
                    }
                }
            }
            Action("Save preset…", { presetName = "" },
                enabled = validSize && template != null && !working && presetName == null)
        }
        presetName?.let { name ->
            CompactTextField(name, { presetName = it }, "Export preset name", enabled = !working)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Action("Cancel", { presetName = null }, enabled = !working)
                Action("Save", {
                    working = true
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                ExportPresets.save(name, current)
                                ExportPresets.names()
                            }
                        }.onSuccess {
                            presets = it
                            presetName = null
                            presetMessage = null
                        }.onFailure {
                            presetMessage = if (it is FileAlreadyExistsException) "A preset with that name already exists."
                                else it.message ?: "Could not save export preset."
                        }
                        working = false
                    }
                }, enabled = valid && Presets.validName(name) && !working)
            }
        }
        presetMessage?.let { Detail(it, error = true) }
        Detail("File format")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for (format in ExportFormat.entries) {
                Action(format.label, { export.options = options.copy(format = format) }, selected = options.format == format)
            }
        }
        Detail("Longest edge (px)")
        CompactTextField(export.size, { if (it.all(Char::isDigit)) export.size = it }, "Longest edge (px)",
            placeholder = "Original size", isError = !validSize)
        if (options.format == ExportFormat.Jpeg) {
            EditSlider("JPEG quality", options.jpegQuality.toFloat(), 1f..100f, SliderFormat.Number, {},
                defaultValue = defaultJpegQuality.toFloat()) { export.options = options.copy(jpegQuality = it.roundToInt()) }
        }
        if (options.format == ExportFormat.HdrPng) {
            Detail("16-bit Rec. 2020 · PQ · 2 stops above reference white. View on an HDR-capable display.")
        } else Box {
            Action("Color space · ${options.colorSpace.label} ▾", { colorSpaceOpen = true })
            EditorDropdown(colorSpaceOpen, { colorSpaceOpen = false }, viewport, Modifier.widthIn(min = 154.dp)) {
                for (colorSpace in ExportColorSpace.entries) EditorDropdownItem(colorSpace.label,
                    selected = colorSpace == options.colorSpace) {
                    export.options = options.copy(colorSpace = colorSpace)
                    colorSpaceOpen = false
                }
            }
        }
        Detail("Noise reduction for photos without editor denoising")
        CompactCheckOption("BM3D", options.denoise, { export.options = options.copy(denoise = it) })
        if (batch) {
            Detail("Filename template")
            CompactTextField(options.filenameTemplate, { export.options = options.copy(filenameTemplate = it) },
                "Filename template", isError = template == null)
            Box {
                Action("Insert token ▾", { tokensOpen = true })
                EditorDropdown(tokensOpen, { tokensOpen = false }, viewport, Modifier.widthIn(min = 155.dp)) {
                    for (token in ExportNameTemplate.tokenNames) EditorDropdownItem("{$token}", selected = false) {
                        tokensOpen = false
                        val suffix = "{$token}"
                        val pattern = options.filenameTemplate
                        export.options = options.copy(filenameTemplate = if (pattern.isEmpty()) suffix else "${pattern}_$suffix")
                    }
                }
            }
            val example = template?.stem(checkNotNull(exampleSource).exportStem, 1, count, captureTime)
            if (example != null) Detail("$example.${options.format.extension}")
            else Detail("Choose a filename template without path separators.", error = true)
            Detail("If a filename exists")
            Box {
                Action("${options.collision.label} ▾", { collisionsOpen = true })
                EditorDropdown(collisionsOpen, { collisionsOpen = false }, viewport, Modifier.widthIn(min = 180.dp)) {
                    for (policy in ExportCollision.entries) EditorDropdownItem(policy.label, policy == options.collision) {
                        export.options = options.copy(collision = policy)
                        collisionsOpen = false
                    }
                }
            }
        }
        Box {
            Action("Metadata · ${options.metadata.label} ▾", { metadataOpen = true })
            EditorDropdown(metadataOpen, { metadataOpen = false }, viewport, Modifier.widthIn(min = 154.dp)) {
                for (policy in ExportMetadata.entries) EditorDropdownItem(policy.label, options.metadata == policy) {
                    export.options = options.copy(metadata = policy)
                    metadataOpen = false
                }
            }
        }
        Action(if (batch) "Choose folder…" else "Save as…", { chooseDestination(photos, current) },
            enabled = valid && !working && state.canExport(photos), primary = true)
    }
}

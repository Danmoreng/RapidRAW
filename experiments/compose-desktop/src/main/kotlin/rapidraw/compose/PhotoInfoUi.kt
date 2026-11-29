package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Container
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val photoInfoDispatcher = Dispatchers.IO.limitedParallelism(1)
private data class LoadedInfo(val details: PhotoInfoMetadata, val basic: PhotoMetadata?)

@Composable
internal fun LibraryPagePicker(workspace: WorkspaceUi, onSelect: (LibraryPage) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (page in LibraryPage.entries) {
            Action(page.label, { onSelect(page) }, selected = workspace.layout.libraryPage == page)
        }
    }
}

@Composable
internal fun PhotoInfoPanel(state: EditorState, photos: List<Photo>, viewport: Container, modifier: Modifier) {
    if (photos.isEmpty()) {
        Column(modifier) { Detail("Select a photo to see its information.") }
        return
    }
    val single = photos.singleOrNull()
    val basic = single?.let(state::metadataOf)
    val loaded by produceState<LoadedInfo?>(null, single?.path, single?.available) {
        value = null
        if (single?.available == true) value = withContext(photoInfoDispatcher) {
            try { LoadedInfo(readPhotoInfoMetadata(single), basic ?: runCatching { readPhotoMetadata(single) }.getOrNull()) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        }
    }
    val extended = loaded?.details
    fun capture(photo: Photo) = state.metadataOf(photo) ?: loaded?.basic.takeIf { photo.id == single?.id }
    var showExif by remember(single?.id) { mutableStateOf(false) }
    val targets = photos.map(Photo::id)
    val editable = photos.all(Photo::editable) && state.canApplyEdits
    fun common(map: (Photo) -> String?): String? {
        val values = photos.map(map).distinct()
        return if (values.size > 1) "Mixed" else values.singleOrNull()
    }
    Column(modifier.verticalScroll(rememberScrollState()).padding(end = 3.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PanelTitle(single?.name ?: "${photos.size} selected")
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                InfoValue("Camera", common { capture(it)?.camera ?: it.capture.camera })
                InfoValue("Lens", extended?.lens ?: common { it.capture.lens })
                InfoValue("Shutter", common { capture(it)?.shutterLabel })
                InfoValue("Aperture", common { capture(it)?.apertureLabel })
                InfoValue("ISO", common { capture(it)?.iso?.toString() })
                InfoValue("Focal length", common { capture(it)?.focalLengthLabel })
                InfoValue("Captured", common { capture(it)?.captureLabel ?: it.capture.date })
                InfoValue("Format", common { it.format.label })
                if (single != null) {
                    InfoValue("Preview", state.previewLabel.takeIf { state.selected?.id == single.id })
                    InfoValue("Image dimensions", state.pixels?.takeIf { state.selected?.id == single.id }
                        ?.let { "${it.sourceWidth} × ${it.sourceHeight}" })
                    InfoValue("File size", extended?.sourceBytes?.let { String.format(Locale.ROOT, "%.1f MiB", it / 1048576.0) })
                    InfoValue("File", single.path.toString(), maxLines = 2)
                    InfoValue("Author", extended?.author)
                    InfoValue("Title", extended?.title)
                    InfoValue("Copyright", extended?.copyright)
                    InfoValue("Comment", extended?.comment)
                    extended?.coordinates?.let { InfoValue("GPS", it) }
                }
            }
        }
        extended?.coordinates?.let { coordinates ->
            Action("Copy GPS coordinates", {
                runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(coordinates), null) }
                    .onFailure { state.showNotice("Could not copy the GPS coordinates.") }
            })
        }
        PanelTitle("Organization")
        val stars = photos.map(state::ratingOf).distinct().singleOrNull()
        InfoValue("Rating", stars?.let { "$it / 5" } ?: "Mixed")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for (rating in 0..5) {
                Action(if (rating == 0) "0" else "$rating★", { state.ratePhotos(targets, rating) },
                    enabled = editable, selected = rating == stars, description = "Rate $rating out of 5")
            }
        }
        val flag = photos.map(state::flagOf).distinct().singleOrNull()
        InfoValue("Flag", flag?.label ?: "Mixed")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (choice in PhotoFlag.entries) {
                Action(choice.label, { state.flagPhotos(targets, choice) }, enabled = editable, selected = flag == choice)
            }
        }
        InfoValue("Colour label", common { state.organizationOf(it).color.label })
        InfoValue("Tags", common { state.organizationOf(it).tags.joinToString(", ").ifBlank { "None" } })
        OrganizePhotosMenu(state, photos.filter(Photo::editable), viewport)
        val rows = extended?.exif.orEmpty()
        if (rows.isNotEmpty()) {
            Action(if (showExif) "Hide extended EXIF" else "Extended EXIF", { showExif = !showExif }, selected = showExif)
            if (showExif) SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    rows.forEach { (name, value) -> InfoValue(name, value) }
                }
            }
        }
    }
}

@Composable
private fun InfoValue(label: String, value: String?, maxLines: Int = Int.MAX_VALUE) {
    if (value.isNullOrBlank()) return
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, Modifier.weight(0.4f), style = style, color = colors.onSurfaceVariant)
        Text(value, Modifier.weight(0.6f), style = style, color = colors.onSurface,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

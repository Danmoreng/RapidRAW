package rapidraw.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.BorderLayout
import java.util.Locale
import javax.swing.JPanel
import kotlin.io.path.name
import kotlinx.coroutines.withContext

private val matte = Color(0xFF18191D)

@Composable
internal fun EditorScreen(state: EditorState, viewport: NativeViewport, chooseFolder: () -> Unit) {
    IslandsTheme {
        val colors = MaterialTheme.colorScheme
        Column(
            modifier = Modifier.fillMaxSize().background(colors.background).padding(islandGap),
            verticalArrangement = Arrangement.spacedBy(islandGap),
        ) {
            Island(Modifier.fillMaxWidth(), padding = 9.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("RapidRAW", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = colors.onSurface)
                    Spacer(Modifier.weight(1f))
                    Action("Open folder…", chooseFolder, primary = true)
                }
            }
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(islandGap)) {
                LibraryPanel(state, Modifier.width(215.dp).fillMaxHeight())
                PreviewPanel(state, viewport, Modifier.weight(1f).fillMaxHeight())
                AdjustmentPanel(state, Modifier.width(238.dp).fillMaxHeight())
            }
            Filmstrip(state, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun LibraryPanel(state: EditorState, modifier: Modifier) {
    Island(modifier) {
        PanelTitle("Library")
        val folder = state.folder
        if (folder == null) {
            Detail("Open a photo folder to begin.")
            return@Island
        }
        val colors = MaterialTheme.colorScheme
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                .background(colors.surfaceVariant).padding(horizontal = 9.dp, vertical = 7.dp),
        ) {
            Text(folder.name.ifBlank { folder.toString() }, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Detail(if (state.photos.size == 1) "1 photo" else "${state.photos.size} photos")
        }
        val listState = rememberLazyListState()
        LaunchedEffect(state.selectedIndex) {
            if (state.selectedIndex >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == state.selectedIndex }) {
                listState.scrollToItem(state.selectedIndex)
            }
        }
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            itemsIndexed(state.photos, key = { _, photo -> photo.path.toString() }) { index, photo ->
                val selected = index == state.selectedIndex
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp))
                        .background(if (selected) colors.primary.copy(alpha = 0.15f) else Color.Transparent)
                        .selectable(selected, role = Role.Tab, onClick = { state.select(index) })
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        photo.name, modifier = Modifier.weight(1f), color = colors.onSurface,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(photo.format.label, style = MaterialTheme.typography.labelMedium,
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun PreviewPanel(state: EditorState, viewport: NativeViewport, modifier: Modifier) {
    Island(modifier, padding = 9.dp) {
        val photo = state.selected
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                PanelTitle(photo?.name ?: "Preview")
                val status = state.gpuError ?: state.message ?: photo?.previewLabel
                    ?: if (state.pattern) "GPU test pattern" else null
                status?.let { Detail(it, error = state.gpuError != null) }
            }
            if (state.canAdjust) {
                Action(if (state.guides) "Hide grid" else "Show grid", state::toggleGuides, selected = state.guides)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(matte)) {
            SwingPanel(
                background = matte,
                factory = {
                    JPanel(BorderLayout()).apply { add(viewport.canvas, BorderLayout.CENTER) }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun AdjustmentPanel(state: EditorState, modifier: Modifier) {
    Island(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PanelTitle("Adjustments", Modifier.weight(1f))
            if (state.canAdjust) Action("Reset", { state.adjustExposure(0f) }, enabled = state.exposure != 0f)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (state.canAdjust) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Exposure", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
                Detail(String.format(Locale.ROOT, "%+.2f EV", state.exposure), numeric = true)
            }
            Slider(
                value = state.exposure, valueRange = -3f..3f, onValueChange = state::adjustExposure,
                modifier = Modifier.fillMaxWidth(),
                colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant),
            )
        } else {
            Detail(if (state.selected == null) "Select a photo to adjust the preview." else "Preview controls unavailable.")
        }

        val photo = state.selected
        if (photo != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PanelTitle("File")
            FileDetail("Format", photo.format.label)
            state.pixels?.let { FileDetail("Preview source", "${it.sourceWidth} × ${it.sourceHeight} px") }
        }
    }
}

@Composable
private fun FileDetail(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { Detail(label) }
        Text(value, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Filmstrip(state: EditorState, modifier: Modifier) {
    if (state.photos.isEmpty()) return
    Island(modifier, padding = 9.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            PanelTitle("Filmstrip")
            Spacer(Modifier.weight(1f))
            Action("‹", { state.select(state.selectedIndex - 1) }, enabled = state.selectedIndex > 0)
            Box(Modifier.padding(horizontal = 10.dp)) { Detail("${state.selectedIndex + 1} / ${state.photos.size}", numeric = true) }
            Action("›", { state.select(state.selectedIndex + 1) }, enabled = state.selectedIndex < state.photos.lastIndex)
        }
        val stripState = rememberLazyListState()
        LaunchedEffect(state.selectedIndex) {
            if (state.selectedIndex >= 0 && stripState.layoutInfo.visibleItemsInfo.none { it.index == state.selectedIndex }) {
                stripState.scrollToItem(state.selectedIndex)
            }
        }
        LazyRow(state = stripState, horizontalArrangement = Arrangement.spacedBy(islandGap)) {
            itemsIndexed(state.photos, key = { _, photo -> photo.path.toString() }) { index, photo ->
                Thumbnail(photo, index == state.selectedIndex, onSelect = { state.select(index) })
            }
        }
    }
}

@Composable
private fun Thumbnail(photo: Photo, selected: Boolean, onSelect: () -> Unit) {
    val raster = photo.raster
    val bitmap by produceState<ImageBitmap?>(null, raster) {
        value = raster?.let {
            withContext(thumbnailDispatcher) {
                try {
                    loadThumbnail(it).toComposeImageBitmap()
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    Column(
        Modifier.width(108.dp).clip(shape)
            .background(if (selected) colors.primary.copy(alpha = 0.12f) else colors.surfaceVariant)
            .border(1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
            .selectable(selected, role = Role.Tab, onClick = onSelect).padding(3.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(60.dp).clip(RoundedCornerShape(3.dp)).background(matte),
            contentAlignment = Alignment.Center,
        ) {
            val image = bitmap
            if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            else Detail(photo.format.label)
        }
        Text(
            photo.name, Modifier.padding(horizontal = 3.dp, vertical = 3.dp),
            color = colors.onSurface, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PanelTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun Detail(text: String, error: Boolean = false, numeric: Boolean = false) {
    Text(
        text,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = if (numeric) FontFamily.Monospace else null,
    )
}

@Composable
private fun Action(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    primary: Boolean = false,
    selected: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier.height(31.dp).clip(shape)
            .background(if (primary) colors.primary else colors.surfaceVariant)
            .border(1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        val tint = if (primary) colors.onPrimary else colors.onSurface
        Text(label, color = tint.copy(alpha = if (enabled) 1f else 0.4f), style = MaterialTheme.typography.labelMedium)
    }
}

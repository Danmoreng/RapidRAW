package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toIntSize
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image

@Composable
internal fun SeriesPanel(state: EditorState, review: SeriesReview, modifier: Modifier) {
    val groups = review.groups
    val current = review.ranked
    val chosen = review.chosen.size
    val names = remember(state.people.groups) {
        state.people.groups.filter { it.name != null }.associateBy(PersonGroup::id)
    }
    val ready = !review.running && state.canChangePhotoEdits
    Island(modifier, padding = 10.dp, spacing = 7.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action("←", state::endSeries, description = "Back to gallery")
            PanelTitle("Series review", Modifier.weight(1f))
            Detail("${review.processed} / ${review.photos.size} originals")
            if (review.running) {
                Action("Stop", review::stop)
            } else if (current.isNotEmpty()) {
                Action("Top 1", { review.chooseBest(1) }, description = "Check the highest ranked photo")
                if (current.size >= 3) Action("Top 3", { review.chooseBest() }, description = "Check the three highest ranked photos")
                Action("Compare ($chosen)", state::compareSeries,
                    enabled = ready && chosen in 2..maxComparisonPhotos, primary = true)
                Action("Pick checked ($chosen)", { state.flagPhotos(review.chosen.toList(), PhotoFlag.Pick) },
                    enabled = ready && chosen > 0)
                val remaining = state.seriesRemainder()
                if (remaining.isNotEmpty()) {
                    Action("Select unpicked (${remaining.size})", state::selectSeriesRemainder, enabled = ready,
                        description = "Select unpicked, unrated and unedited originals in the gallery")
                }
            }
        }
        if (review.running) {
            LinearProgressIndicator(progress = { review.processed.toFloat() / review.photos.size }, modifier = Modifier.fillMaxWidth())
        }
        SeriesAnalysisStatus(state, review)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (groups.size > 1) {
            SeriesRow {
                Action("All (${review.shots.size})", { review.showGroup(null) }, selected = review.group == null)
                for ((number, photos) in groups) {
                    val faces = photos.first().faces.size
                    val count = if (faces == 0) "" else if (faces == 1) " · 1 face" else " · $faces faces"
                    val size = if (photos.size == 1) "1 photo" else "${photos.size} photos"
                    Action("Group ${number + 1}$count · $size", { review.showGroup(number) },
                        selected = review.group == number)
                }
            }
        }
        key(review, review.group) {
            var focus by remember { mutableStateOf<SeriesFocus?>(null) }
            val faces = if (review.group == null) emptyList() else current.firstOrNull()?.faces.orEmpty()
            if (current.isNotEmpty()) {
                SeriesRow {
                    Action("Full frame", { focus = null }, selected = focus == null)
                    faces.forEachIndexed { index, face ->
                        val samePerson = face.person?.takeIf { person -> current.all { it.faces[index].person == person } }
                        val label = names[samePerson]?.matchLabel(current.all { shot -> shot.faces[index].confirmed })
                        Action(label ?: "Face ${index + 1}", { focus = SeriesFocus(face.x, face.y, index) },
                            selected = focus?.slot == index)
                    }
                    if (focus != null) {
                        Action("−", { focus = focus?.zoom(0.7f) }, description = "Zoom out")
                        Action("+", { focus = focus?.zoom(1.4f) }, description = "Zoom in")
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val grid = rememberLazyGridState()
                val capacity = ((maxWidth - 14.dp) / 285.dp).toInt().coerceAtLeast(1)
                val columns = when (current.size) {
                    4 -> min(2, capacity)
                    5, 6 -> min(3, capacity)
                    else -> current.size.coerceIn(1, capacity)
                }
                val rows = (current.size + columns - 1) / columns
                val available = maxHeight / rows.coerceAtLeast(1) - 69.dp
                val preferred = (maxWidth / columns) * 0.64f
                val cellHeight = minOf(preferred, available.coerceAtLeast(160.dp))
                LazyVerticalGrid(GridCells.Fixed(columns), state = grid, modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(end = 14.dp, bottom = 3.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    itemsIndexed(current, key = { _, shot -> shot.photo.id }) { index, shot ->
                        val photo = shot.photo
                        val checked = photo.id in review.chosen
                        val color = MaterialTheme.colorScheme
                        val shape = RoundedCornerShape(7.dp)
                        Column(Modifier.clip(shape).background(color.surfaceVariant)
                            .border(1.dp, if (checked) color.primary else color.outlineVariant, shape).padding(5.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                CompactCheckOption("#${index + 1}", checked, { review.toggle(photo) },
                                    !review.running && (checked || chosen < maxComparisonPhotos), Modifier)
                                Text(photo.name, Modifier.weight(1f), color = color.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                                    style = MaterialTheme.typography.labelMedium)
                                val picked = state.flagOf(photo) == PhotoFlag.Pick
                                Action(if (picked) "Picked" else "Pick", {
                                    state.flagPhotos(listOf(photo.id), if (picked) PhotoFlag.None else PhotoFlag.Pick)
                                }, enabled = ready, selected = picked)
                            }
                            SeriesImage(shot, focus, { focus = it }, Modifier.fillMaxWidth().height(cellHeight))
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FlagBadge(state.flagOf(photo))
                                val blinking = shot.faces.filter { it.closed }.mapNotNull { names[it.person]?.matchLabel(it.confirmed) }
                                val label = when {
                                    review.models == null -> "Focus and exposure"
                                    shot.faces.isEmpty() -> "No face detected"
                                    blinking.isNotEmpty() && blinking.size == shot.blinks -> "Possible blink · ${blinking.joinToString()}"
                                    shot.blinks == 1 -> "1 possible blink"
                                    shot.blinks > 1 -> "${shot.blinks} possible blinks"
                                    else -> "No blink detected"
                                }
                                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                    color = if (shot.blinks > 0) color.error else color.onSurfaceVariant)
                                if (shot.faces.isNotEmpty()) Detail(if (shot.faces.size == 1) "1 face" else "${shot.faces.size} faces")
                            }
                        }
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(grid), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun SeriesAnalysisStatus(state: EditorState, review: SeriesReview) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Detail(when {
            review.models == null -> "Unedited previews · Focus and exposure only"
            review.provider == null && review.running -> "Preparing local face analysis…"
            review.provider == null -> "Unedited previews · Local face analysis"
            else -> "Unedited previews · Possible blinks, sharpness and exposure · ${review.provider?.label}"
        })
        if (review.models == null && state.photoModelRuntimeReady) {
            val model = PhotoModel.Faces
            when {
                state.photoModelReady(model) -> Action("Analyze faces", { state.restartSeries(true) }, enabled = !review.running)
                state.photoModelDownloading == model -> {
                    Detail("Face model · ${(state.photoModelProgress?.downloaded ?: 0L) / 1_000_000} MB")
                    Action("Pause", state::pausePhotoModelDownload)
                }
                else -> Action("Download face model · ${state.photoModelMegabytes(model)} MB",
                    { state.downloadPhotoModel(model) }, enabled = state.photoModelDownloading == null)
            }
            state.photoModelError(model)?.let { Detail(it, error = true) }
        }
        if (review.failures.isNotEmpty()) {
            if (!review.running && review.models != null) Action("Review without faces", { state.restartSeries(false) })
            Text("Skipped ${review.failures.size} · ${review.failures.first()}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun SeriesRow(content: @Composable RowScope.() -> Unit) {
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp), content = content)
    if (scroll.maxValue in 1 until Int.MAX_VALUE) HorizontalScrollbar(rememberScrollbarAdapter(scroll), Modifier.fillMaxWidth())
}

private data class SeriesFocus(val x: Float, val y: Float, val slot: Int? = null, val scale: Float = 1f) {
    fun zoom(factor: Float) = copy(scale = (scale * factor).coerceIn(0.25f, 4f))
}

private data class SeriesWindow(val source: IntOffset, val span: IntSize, val offset: IntOffset, val size: IntSize)

private fun seriesWindow(image: ImageBitmap, view: IntSize, focus: SeriesFocus?, faces: List<SeriesFace>): SeriesWindow {
    val width = image.width
    val height = image.height
    val fit = min(view.width.toFloat() / width, view.height.toFloat() / height)
    if (focus == null) {
        val size = IntSize((width * fit).roundToInt(), (height * fit).roundToInt())
        return SeriesWindow(IntOffset.Zero, IntSize(width, height),
            IntOffset((view.width - size.width) / 2, (view.height - size.height) / 2), size)
    }
    val eye = focus.slot?.let(faces::getOrNull)
    val spanHeight = (eye?.size?.times(1.75f) ?: 0.24f) * height / focus.scale
    val scale = maxOf(view.width.toFloat() / width, view.height.toFloat() / height, view.height / spanHeight)
    val w = (view.width / scale).roundToInt().coerceIn(1, width)
    val h = (view.height / scale).roundToInt().coerceIn(1, height)
    val x = ((eye?.x ?: focus.x) * width - w / 2f).roundToInt().coerceIn(0, width - w)
    val y = (((eye?.y ?: focus.y) + (eye?.size ?: 0f) * 0.1f) * height - h / 2f).roundToInt().coerceIn(0, height - h)
    return SeriesWindow(IntOffset(x, y), IntSize(w, h), IntOffset.Zero, view)
}

@Composable
private fun SeriesImage(shot: SeriesShot, focus: SeriesFocus?, change: (SeriesFocus?) -> Unit, modifier: Modifier) {
    val bitmap by produceState<ImageBitmap?>(null, shot) {
        value = withContext(Dispatchers.Default) { Image.makeFromEncoded(shot.jpeg).use { it.toComposeImageBitmap() } }
    }
    val color = MaterialTheme.colorScheme
    val image = bitmap
    if (image == null) {
        Box(modifier.background(color.background))
        return
    }
    Canvas(modifier.background(color.background).pointerInput(shot, focus, image) {
        detectTapGestures { point ->
            val area = seriesWindow(image, size, focus, shot.faces)
            val u = (point.x - area.offset.x) / area.size.width
            val v = (point.y - area.offset.y) / area.size.height
            if (u in 0f..1f && v in 0f..1f) {
                val x = (area.source.x + u * area.span.width) / image.width
                val y = (area.source.y + v * area.span.height) / image.height
                change(if (focus == null) SeriesFocus(x, y) else null)
            }
        }
    }) {
        val area = seriesWindow(image, size.toIntSize(), focus, shot.faces)
        drawImage(image, area.source, area.span, area.offset, area.size, filterQuality = FilterQuality.Medium)
        if (focus == null) for (face in shot.faces) {
            if (face.closed) drawCircle(color.error, face.size * area.size.height * 0.65f,
                Offset(area.offset.x + face.x * area.size.width, area.offset.y + face.y * area.size.height), style = Stroke(1.5.dp.toPx()))
        }
    }
}

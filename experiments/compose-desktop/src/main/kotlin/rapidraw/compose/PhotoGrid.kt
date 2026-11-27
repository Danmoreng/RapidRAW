package rapidraw.compose

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import java.awt.Container
import kotlin.io.path.name

@Composable
internal fun PhotoGrid(state: EditorState, viewport: Container, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberLazyGridState()
    val focus = remember { FocusRequester() }
    val count = state.marked.size.takeIf { it > 0 } ?: if (state.selected != null) 1 else 0
    Island(modifier, padding = 8.dp) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(state.folder?.name ?: "Library", color = colors.onSurface, style = MaterialTheme.typography.titleMedium)
                Text("${state.photos.size} photos · $count selected", color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                Action("Compare RAWs", state::beginCulling, enabled = state.canCullSelection)
                RatingFilter(state, viewport)
                GridFlagFilter(state, viewport)
                Action("Pick", { state.flagSelected(PhotoFlag.Pick) }, enabled = state.canApplyEdits)
                Action("Reject", { state.flagSelected(PhotoFlag.Reject) }, enabled = state.canApplyEdits)
                Action("Clear flag", { state.flagSelected(PhotoFlag.None) }, enabled = state.canApplyEdits)
            }
            if (state.photos.isEmpty()) {
                Text(state.message ?: "Open a photo folder.", color = colors.onSurfaceVariant)
            } else {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val columns = ((maxWidth - 20.dp) / 178.dp).toInt().coerceAtLeast(1)
                    val cellHeight = (((maxWidth - 20.dp) / columns) * 0.74f).coerceIn(105.dp, 260.dp)
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        state = scroll,
                        modifier = Modifier.fillMaxSize().onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            if (event.key == Key.Enter) {
                                state.showLibrary(false)
                                return@onPreviewKeyEvent true
                            }
                            val delta = when (event.key) {
                                Key.DirectionLeft -> -1
                                Key.DirectionRight -> 1
                                Key.DirectionUp -> -columns
                                Key.DirectionDown -> columns
                                else -> return@onPreviewKeyEvent false
                            }
                            if (!state.canStep(delta)) return@onPreviewKeyEvent false
                            state.selectInGrid(state.selectedIndex + delta, event.isShiftPressed, event.isCtrlPressed)
                            true
                        }.focusRequester(focus).focusable(),
                        contentPadding = PaddingValues(end = 13.dp, bottom = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(state.photos, key = { _, photo -> photo.path }) { index, photo ->
                            var modifiers by remember { mutableStateOf(false to false) }
                            Thumbnail(
                                photo, state.ratingOf(photo), state.flagOf(photo),
                                photo.path in state.marked || (state.marked.isEmpty() && index == state.selectedIndex),
                                Modifier.height(cellHeight).pointerInput(photo.path) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        val keys = currentEvent.keyboardModifiers
                                        modifiers = keys.isShiftPressed to keys.isCtrlPressed
                                    }
                                },
                                onSelect = {
                                    state.selectInGrid(index, modifiers.first, modifiers.second)
                                    modifiers = false to false
                                },
                            )
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
        }
    }
    val hasPhotos = state.photos.isNotEmpty()
    LaunchedEffect(hasPhotos) {
        if (hasPhotos) focus.requestFocus()
    }
    LaunchedEffect(state.selectedIndex, state.photos) {
        val index = state.selectedIndex
        if (index in state.photos.indices && scroll.layoutInfo.visibleItemsInfo.none { it.index == index }) {
            scroll.scrollToItem(index)
        }
    }
}

@Composable
private fun GridFlagFilter(state: EditorState, viewport: Container) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Action("${state.flagFilter.label} ▾", { expanded = true })
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(124.dp)) {
            for (flag in FlagFilter.entries) {
                EditorDropdownItem(flag.label, selected = flag == state.flagFilter) {
                    state.filterByFlag(flag)
                    expanded = false
                }
            }
        }
    }
}

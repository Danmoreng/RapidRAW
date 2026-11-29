package rapidraw.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container

private enum class FilmstripFilter { Rating, Flag, Color }

@Composable
internal fun FilmstripFilters(state: EditorState, viewport: Container) {
    var open by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<FilmstripFilter?>(null) }
    val active = state.minimumRating > 0 || state.flagFilter != FlagFilter.All || state.colorFilter != null
    val close = { open = false; filter = null }
    Box {
        EditorIconButton(EditorIcon.Filter, "Filter filmstrip by rating, flag or color", {
            if (open) close() else open = true
        }, selected = active || open)
        EditorDropdown(open, close, viewport, Modifier.width(168.dp)) {
            if (filter != null) {
                EditorDropdownItem("‹ Filters", selected = false) { filter = null }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            when (filter) {
                null -> {
                    val rating = if (state.minimumRating == 0) "All ratings" else "${state.minimumRating}★ and up"
                    EditorDropdownItem("$rating ›", selected = false) { filter = FilmstripFilter.Rating }
                    EditorDropdownItem("${state.flagFilter.label} ›", selected = false) { filter = FilmstripFilter.Flag }
                    EditorDropdownItem("${state.colorFilter?.label ?: "All colors"} ›", selected = false) {
                        filter = FilmstripFilter.Color
                    }
                    if (active) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        EditorDropdownItem("Clear rating, flag and color", selected = false) {
                            close()
                            state.clearPhotoLabelFilters()
                        }
                    }
                }
                FilmstripFilter.Rating -> for (rating in 0..5) {
                    EditorDropdownItem(if (rating == 0) "All ratings" else "$rating★ and up", rating == state.minimumRating) {
                        close()
                        state.filterByRating(rating)
                    }
                }
                FilmstripFilter.Flag -> for (flag in FlagFilter.entries) {
                    EditorDropdownItem(flag.label, flag == state.flagFilter) {
                        close()
                        state.filterByFlag(flag)
                    }
                }
                FilmstripFilter.Color -> {
                    EditorDropdownItem("All colors", state.colorFilter == null) {
                        close()
                        state.filterByColor(null)
                    }
                    for (label in PhotoColorLabel.entries) {
                        EditorDropdownItem(label.label, label == state.colorFilter,
                            leading = { ColorLabelDot(label, accessible = false) }) {
                            close()
                            state.filterByColor(label)
                        }
                    }
                }
            }
        }
    }
}

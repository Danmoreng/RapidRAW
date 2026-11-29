package rapidraw.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged

internal class ShortcutFocus {
    private val textFields = mutableSetOf<Any>()
    val editingText: Boolean get() = textFields.isNotEmpty()

    fun setTextFocus(field: Any, focused: Boolean) {
        if (focused) textFields.add(field) else textFields.remove(field)
    }
}

internal val LocalShortcutFocus = staticCompositionLocalOf<ShortcutFocus> { error("No shortcut focus tracker.") }

@Composable
internal fun Modifier.shortcutTextEntry(): Modifier {
    val tracker = LocalShortcutFocus.current
    val field = remember { Any() }
    DisposableEffect(tracker, field) { onDispose { tracker.setTextFocus(field, false) } }
    return onFocusChanged { tracker.setTextFocus(field, it.isFocused) }
}

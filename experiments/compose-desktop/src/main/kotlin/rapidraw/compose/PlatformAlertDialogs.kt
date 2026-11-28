package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.BasicAlertDialogOverride
import androidx.compose.material3.BasicAlertDialogOverrideScope
import androidx.compose.material3.ExperimentalMaterial3ComponentOverrideApi
import androidx.compose.material3.LocalBasicAlertDialogOverride
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.size
import androidx.compose.ui.window.WindowDecoration
import androidx.compose.ui.window.v2.DialogWindow
import androidx.compose.ui.window.v2.WindowBoundsProvider
import androidx.compose.ui.window.v2.WindowPositionProvider
import androidx.compose.ui.window.v2.WindowSizeProvider
import androidx.compose.ui.window.v2.rememberDialogState
import com.sun.jna.Platform

internal val LocalAlertDialogRefit = staticCompositionLocalOf<(() -> Unit)?> { null }

@OptIn(ExperimentalMaterial3ComponentOverrideApi::class)
@Composable
internal fun PlatformAlertDialogs(content: @Composable () -> Unit) {
    if (Platform.isWindows()) {
        CompositionLocalProvider(LocalBasicAlertDialogOverride provides WindowsAlertDialog, content = content)
    } else {
        content()
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3ComponentOverrideApi::class)
private object WindowsAlertDialog : BasicAlertDialogOverride {
    private val contentBounds = WindowBoundsProvider(
        WindowSizeProvider {
            // Material's body uses a weighted column and needs a finite height during measurement.
            val available = windowMetrics.screen.availableBounds.size
            contentToWindowSize(measureWindowContent(maxWidth = available.width, maxHeight = available.height))
        },
        WindowPositionProvider.AlignedToParentWindow(Alignment.Center, Alignment.Center),
    )

    @Composable
    override fun BasicAlertDialogOverrideScope.BasicAlertDialog() {
        // Fit the owned window before showing it. Resizing a transparent scene layer while it
        // records can cause Skiko's Direct3D renderer to re-enter the same recording.
        val state = rememberDialogState(initialBoundsProvider = contentBounds)
        val sliderValueFocus = remember { mutableStateOf<FocusRequester?>(null) }
        val refit = remember(state) {
            { if (state.isInitialized) state.requestBounds(contentBounds) }
        }
        DialogWindow(
            onCloseRequest = onDismissRequest,
            state = state,
            title = "RapidRAW",
            decoration = WindowDecoration.Undecorated(),
            resizable = false,
            onPreviewKeyEvent = { event ->
                if (sliderValueFocus.value == null && properties.dismissOnBackPress &&
                    event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                    onDismissRequest()
                    true
                } else {
                    false
                }
            },
        ) {
            Box(
                modifier.widthIn(min = 280.dp, max = 560.dp).background(MaterialTheme.colorScheme.surface),
                propagateMinConstraints = true,
            ) {
                CompositionLocalProvider(
                    LocalAlertDialogRefit provides refit, LocalSliderValueFocus provides sliderValueFocus, content = content,
                )
            }
        }
    }
}

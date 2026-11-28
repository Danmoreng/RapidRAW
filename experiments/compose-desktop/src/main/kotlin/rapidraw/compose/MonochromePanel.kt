package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container

private enum class PhotoFilter(val hue: Float, val strength: Float) {
    None(0f, 0f),
    Red(0f, 100f),
    Orange(30f, 85f),
    Yellow(55f, 60f),
    Green(120f, 70f),
    Blue(225f, 80f),
}

// Toning recipes from the original RapidRAW Black & White panel.
private enum class ToneLook(val settings: MonochromeToning, val label: String) {
    None(MonochromeToning(), "None"),
    Sepia(MonochromeToning(30f, 35f, 40f, 30f), "Sepia"),
    Selenium(MonochromeToning(310f, 22f, 40f, 0f), "Selenium"),
    Platinum(MonochromeToning(32f, 16f, 42f, 12f), "Platinum"),
    Gold(MonochromeToning(215f, 20f, 215f, 14f), "Gold"),
    Cyanotype(MonochromeToning(210f, 60f, 210f, 50f), "Cyanotype"),
    Split(MonochromeToning(215f, 25f, 45f, 25f), "Split tone"),
}

private fun EditorState.changeMonochrome(transform: (Monochrome) -> Monochrome) {
    val current = edit
    changeEdit(current.copy(monochrome = transform(current.monochrome)))
}

@Composable
internal fun MonochromePanel(state: EditorState, photoViewport: Container) {
    val mono = state.edit.monochrome
    fun setEnabled(enabled: Boolean) {
        state.changeMonochrome { it.copy(enabled = enabled) }
        state.finishEdit()
    }
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Action("Color", { setEnabled(false) }, selected = !mono.enabled)
        Action("Black & white", { setEnabled(true) }, selected = mono.enabled)
    }
    if (!mono.enabled) return
    MonochromeChoice("Film", FilmResponse.entries, mono.film, FilmResponse::label, photoViewport) { film ->
        state.changeMonochrome { it.copy(film = film) }
        state.finishEdit()
    }
    val filter = PhotoFilter.entries.firstOrNull {
        it.strength == mono.filterStrength && (it == PhotoFilter.None || it.hue == mono.filterHue)
    }
    MonochromeChoice("Filter", PhotoFilter.entries, filter, PhotoFilter::name, photoViewport) { choice ->
        state.changeMonochrome { current ->
            current.copy(
                filterHue = if (choice == PhotoFilter.None) current.filterHue else choice.hue,
                filterStrength = choice.strength,
            )
        }
        state.finishEdit()
    }
    HueSlider("Filter hue", mono.filterHue, state::finishEdit) { value ->
        state.changeMonochrome { it.copy(filterHue = value) }
    }
    EditSlider("Filter strength", mono.filterStrength, 0f..100f, SliderFormat.Number,
        state::finishEdit, palette = SliderPalette.saturation(mono.filterHue)) { value ->
        state.changeMonochrome { it.copy(filterStrength = value) }
    }
}

@Composable
internal fun MonochromeMixer(state: EditorState, workspace: WorkspaceUi, photoViewport: Container) {
    val color = workspace.layout.mixerColor
    val value = state.edit.monochrome.mix[color.ordinal]
    MonochromeChoice("Color range", MixerColor.entries, color, MixerColor::name, photoViewport) {
        workspace.update { copy(mixerColor = it) }
    }
    EditSlider("Luminance", value, -100f..100f, SliderFormat.Signed, state::finishEdit, palette = SliderPalette.tone) { changed ->
        state.changeMonochrome { mono ->
            mono.copy(mix = mono.mix.mapIndexed { index, current -> if (index == color.ordinal) changed else current })
        }
    }
    Action("Reset mixer", {
        state.changeMonochrome { it.copy(mix = List(MixerColor.entries.size) { 0f }) }
        state.finishEdit()
    }, enabled = state.edit.monochrome.mix.any { it != 0f })
}

@Composable
internal fun MonochromeToningPanel(state: EditorState, photoViewport: Container) {
    val tone = state.edit.monochrome.toning
    val style = ToneLook.entries.firstOrNull {
        if (it == ToneLook.None) tone.shadowSaturation == 0f && tone.highlightSaturation == 0f
        else it.settings == tone
    }
    fun updateTone(transform: (MonochromeToning) -> MonochromeToning) {
        state.changeMonochrome { it.copy(toning = transform(it.toning)) }
    }
    MonochromeChoice("Look", ToneLook.entries, style, ToneLook::label, photoViewport) { look ->
        updateTone {
            if (look == ToneLook.None) it.copy(shadowSaturation = 0f, highlightSaturation = 0f)
            else look.settings
        }
        state.finishEdit()
    }
    HueSlider("Shadow hue", tone.shadowHue, state::finishEdit) { value ->
        updateTone { it.copy(shadowHue = value) }
    }
    EditSlider("Shadow saturation", tone.shadowSaturation, 0f..100f, SliderFormat.Number,
        state::finishEdit, palette = SliderPalette.saturation(tone.shadowHue)) { value ->
        updateTone { it.copy(shadowSaturation = value) }
    }
    HueSlider("Highlight hue", tone.highlightHue, state::finishEdit) { value ->
        updateTone { it.copy(highlightHue = value) }
    }
    EditSlider("Highlight saturation", tone.highlightSaturation, 0f..100f, SliderFormat.Number,
        state::finishEdit, palette = SliderPalette.saturation(tone.highlightHue)) { value ->
        updateTone { it.copy(highlightSaturation = value) }
    }
    EditSlider("Toning balance", tone.balance, -100f..100f, SliderFormat.Signed, state::finishEdit) { value ->
        updateTone { it.copy(balance = value) }
    }
}

@Composable
private fun <T> MonochromeChoice(
    description: String,
    choices: List<T>,
    selected: T?,
    label: (T) -> String,
    photoViewport: Container,
    onSelected: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Action("$description · ${selected?.let(label) ?: "Custom"} ▾", { open = !open }, description = description)
        EditorDropdown(open, { open = false }, photoViewport, Modifier) {
            for (choice in choices) {
                EditorDropdownItem(label(choice), choice == selected) {
                    onSelected(choice)
                    open = false
                }
            }
        }
    }
}

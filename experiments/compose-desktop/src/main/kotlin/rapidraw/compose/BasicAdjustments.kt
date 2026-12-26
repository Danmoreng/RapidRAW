package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Container

@Composable
internal fun BasicAdjustments(state: EditorState, photoViewport: Container, developed: DevelopedRaw?) {
    val edit = state.edit
    val divider = MaterialTheme.colorScheme.outlineVariant
    if (!state.pattern) {
        TreatmentChoice(edit.monochrome.enabled) { monochrome ->
            val current = state.edit
            if (current.monochrome.enabled != monochrome) {
                state.changeEdit(current.copy(monochrome = current.monochrome.copy(enabled = monochrome)))
                state.finishEdit()
            }
        }
        if (developed != null) {
            HorizontalDivider(color = divider)
            RawProfileMenu(state, developed, photoViewport)
        }
        HorizontalDivider(color = divider)
        WhiteBalanceAdjustments(state, canPickOnRaw = developed != null)
        HorizontalDivider(color = divider)
    }
    Column {
        EditSlider("Exposure", edit.exposure, -5f..5f, SliderFormat.Exposure, state::finishEdit, palette = SliderPalette.tone) {
            state.changeEdit(state.edit.copy(exposure = it))
        }
        if (!state.pattern) {
            SignedSlider("Contrast", edit.contrast, state::finishEdit, palette = SliderPalette.contrast) {
                state.changeEdit(state.edit.copy(contrast = it))
            }
            SignedSlider("Highlights", edit.highlights, state::finishEdit, palette = SliderPalette.tone) {
                state.changeEdit(state.edit.copy(highlights = it))
            }
            SignedSlider("Shadows", edit.shadows, state::finishEdit, palette = SliderPalette.tone) {
                state.changeEdit(state.edit.copy(shadows = it))
            }
            SignedSlider("Whites", edit.whites, state::finishEdit, palette = SliderPalette.tone) {
                state.changeEdit(state.edit.copy(whites = it))
            }
            SignedSlider("Blacks", edit.blacks, state::finishEdit, palette = SliderPalette.tone) {
                state.changeEdit(state.edit.copy(blacks = it))
            }
            SignedSlider("Brightness", edit.brightness, state::finishEdit, palette = SliderPalette.tone) {
                state.changeEdit(state.edit.copy(brightness = it))
            }
        }
    }
    if (!state.pattern) {
        HorizontalDivider(color = divider)
        Column {
            SignedSlider("Texture", edit.structure, state::finishEdit) { state.changeEdit(state.edit.copy(structure = it)) }
            SignedSlider("Clarity", edit.clarity, state::finishEdit) { state.changeEdit(state.edit.copy(clarity = it)) }
            SignedSlider("Dehaze", edit.dehaze, state::finishEdit) { state.changeEdit(state.edit.copy(dehaze = it)) }
            if (!edit.monochrome.enabled) {
                SignedSlider("Vibrance", edit.vibrance, state::finishEdit, palette = SliderPalette.colorIntensity) {
                    state.changeEdit(state.edit.copy(vibrance = it))
                }
                SignedSlider("Saturation", edit.saturation, state::finishEdit, palette = SliderPalette.colorIntensity) {
                    state.changeEdit(state.edit.copy(saturation = it))
                }
            }
        }
    }
}

@Composable
private fun TreatmentChoice(monochrome: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(6.dp)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 126.dp
        Row(Modifier.fillMaxWidth().clip(shape).background(colors.surfaceVariant).padding(2.dp).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            for (blackAndWhite in listOf(false, true)) {
                val label = if (blackAndWhite) "Black & White" else "Color"
                val selected = monochrome == blackAndWhite
                Box(Modifier.weight(if (blackAndWhite) 0.60f else 0.40f).height(23.dp).clip(RoundedCornerShape(4.dp))
                    .background(if (selected) colors.primary.copy(alpha = 0.16f) else Color.Transparent)
                    .selectable(selected, role = Role.RadioButton, onClick = { onSelect(blackAndWhite) }),
                    contentAlignment = Alignment.Center) {
                    Text(if (compact && blackAndWhite) "B&W" else label,
                        Modifier.semantics { if (compact && blackAndWhite) contentDescription = label },
                        color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun WhiteBalanceAdjustments(state: EditorState, canPickOnRaw: Boolean) {
    val edit = state.edit
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("White balance", Modifier.align(Alignment.CenterVertically), color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        if (canPickOnRaw) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Action("As shot", {
                    if (state.pickingWhiteBalance) state.toggleWhiteBalancePicker()
                    state.changeEdit(state.edit.copy(temperature = 0f, tint = 0f))
                    state.finishEdit()
                }, enabled = edit.temperature != 0f || edit.tint != 0f, description = "Reset white balance to as shot")
                EditorIconButton(EditorIcon.Pipette, "White balance picker", state::toggleWhiteBalancePicker,
                    enabled = state.canPickWhiteBalance, selected = state.pickingWhiteBalance)
            }
        }
    }
    if (state.pickingWhiteBalance && canPickOnRaw) Detail("Click a neutral area in the photo.")
    Column {
        SignedSlider("Temperature", edit.temperature, state::finishEdit, palette = SliderPalette.temperature) {
            state.changeEdit(state.edit.copy(temperature = it))
        }
        SignedSlider("Tint", edit.tint, state::finishEdit, palette = SliderPalette.tint) {
            state.changeEdit(state.edit.copy(tint = it))
        }
    }
}

@Composable
private fun RawProfileMenu(state: EditorState, developed: DevelopedRaw, photoViewport: Container) {
    val stored = state.edit.rawProfile
    val missingCanon = stored.canon && !developed.hasCanonProfiles
    val current = if (missingCanon) RawProfile.Basic else stored.matchedFrom ?: stored
    val matched = stored.matchedFrom != null
    var expanded by remember(state.selected?.id) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        Action("${current.label} ▾", { expanded = true }, description = "RAW profile, ${current.label}",
            modifier = Modifier.fillMaxWidth())
        EditorDropdown(expanded, { expanded = false }, photoViewport, Modifier.width(maxWidth)) {
            for (option in RawProfile.entries) {
                if (option.matchedFrom != null || (option.canon && !developed.hasCanonProfiles)) continue
                EditorDropdownItem(option.label, selected = option == current) {
                    state.setRawProfile(option.withCameraMatch(matched && developed.hasCameraMatch))
                    expanded = false
                }
            }
        }
    }
    if (missingCanon) Detail("Saved profile requires EOS R6 Mark III")
    if (!current.canon) {
        CompactCheckOption(
            "Match Camera", matched, { state.setRawProfile(current.withCameraMatch(it)) },
            enabled = developed.hasCameraMatch || matched,
        )
        if (!developed.hasCameraMatch) Detail("No usable camera preview. Showing ${current.label}.")
    }
}

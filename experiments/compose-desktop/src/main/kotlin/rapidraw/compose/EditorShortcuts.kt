package rapidraw.compose

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.type
import java.awt.event.InputEvent
import java.awt.event.KeyEvent as AwtKeyEvent
import javax.swing.KeyStroke

internal enum class ShortcutGroup(val title: String) {
    Library("Library"), Photo("Photo"), Adjustments("Adjustments"), View("View"), Panels("Panels"),
}

internal class EditorShortcut(val title: String, val group: ShortcutGroup, vararg combinations: String) {
    val keys: List<KeyStroke> = combinations.map { checkNotNull(KeyStroke.getKeyStroke(it)) { "Invalid shortcut: $it" } }
    val hint: String get() = label(keys.first())
    val display: String get() = keys.joinToString("  /  ", transform = ::label)

    fun matches(event: KeyEvent): Boolean {
        val released = when (event.type) {
            KeyEventType.KeyDown -> false
            KeyEventType.KeyUp -> true
            else -> return false
        }
        val modifiers = (if (event.isCtrlPressed) InputEvent.CTRL_DOWN_MASK else 0) or
            (if (event.isShiftPressed) InputEvent.SHIFT_DOWN_MASK else 0) or
            (if (event.isAltPressed) InputEvent.ALT_DOWN_MASK else 0) or
            (if (event.isMetaPressed) InputEvent.META_DOWN_MASK else 0)
        return KeyStroke.getKeyStroke(event.key.nativeKeyCode, modifiers, released) in keys
    }

    private fun label(stroke: KeyStroke): String = buildList {
        if (stroke.modifiers and InputEvent.CTRL_DOWN_MASK != 0) add("Ctrl")
        if (stroke.modifiers and InputEvent.ALT_DOWN_MASK != 0) add("Alt")
        if (stroke.modifiers and InputEvent.SHIFT_DOWN_MASK != 0) add("Shift")
        add(when (stroke.keyCode) {
            AwtKeyEvent.VK_COMMA -> ","
            AwtKeyEvent.VK_EQUALS -> "="
            AwtKeyEvent.VK_MINUS -> "-"
            AwtKeyEvent.VK_OPEN_BRACKET -> "["
            AwtKeyEvent.VK_CLOSE_BRACKET -> "]"
            else -> AwtKeyEvent.getKeyText(stroke.keyCode)
        })
    }.joinToString("+")
}

internal object EditorShortcuts {
    val OpenFolder = EditorShortcut("Open photo folder", ShortcutGroup.Library, "ctrl O")
    val OpenPhoto = EditorShortcut("Open selected photo", ShortcutGroup.Library, "ENTER")
    val ToggleGallery = EditorShortcut("Switch between gallery and editor", ShortcutGroup.Library, "ctrl G")
    val SelectAll = EditorShortcut("Select all visible photos", ShortcutGroup.Library, "ctrl A")
    val FindPhotos = EditorShortcut("Focus photo search", ShortcutGroup.Library, "ctrl F")
    val CopyPath = EditorShortcut("Copy photo path", ShortcutGroup.Library, "ctrl L")
    val Settings = EditorShortcut("Open settings", ShortcutGroup.Library, "ctrl COMMA")
    val PreviousPhoto = EditorShortcut("Previous photo", ShortcutGroup.Library, "LEFT", "PAGE_UP", "alt LEFT")
    val NextPhoto = EditorShortcut("Next photo", ShortcutGroup.Library, "RIGHT", "PAGE_DOWN", "alt RIGHT")

    val Rating = (0..5).map { rating ->
        val title = when (rating) {
            0 -> "Clear rating"
            1 -> "Rate 1 star"
            else -> "Rate $rating stars"
        }
        EditorShortcut(title, ShortcutGroup.Photo, "$rating")
    }
    val Pick = EditorShortcut("Toggle pick flag", ShortcutGroup.Photo, "shift P")
    val Reject = EditorShortcut("Toggle reject flag", ShortcutGroup.Photo, "X")
    val Unflag = EditorShortcut("Clear photo flag", ShortcutGroup.Photo, "U")
    val Trash = EditorShortcut("Move selected photos to trash", ShortcutGroup.Photo, "DELETE")
    val ColorLabels = PhotoColorLabel.entries.mapIndexed { index, color ->
        EditorShortcut(if (color == PhotoColorLabel.None) "Clear color label" else "Mark ${color.label.lowercase()}",
            ShortcutGroup.Photo, "shift $index")
    }

    val Save = EditorShortcut("Save edits", ShortcutGroup.Adjustments, "ctrl S")
    val Undo = EditorShortcut("Undo", ShortcutGroup.Adjustments, "ctrl Z")
    val Redo = EditorShortcut("Redo", ShortcutGroup.Adjustments, "ctrl Y")
    val Copy = EditorShortcut("Copy adjustments", ShortcutGroup.Adjustments, "ctrl C")
    val Paste = EditorShortcut("Paste adjustments", ShortcutGroup.Adjustments, "ctrl V")
    val RotateLeft = EditorShortcut("Rotate left", ShortcutGroup.Adjustments, "OPEN_BRACKET")
    val RotateRight = EditorShortcut("Rotate right", ShortcutGroup.Adjustments, "CLOSE_BRACKET")

    val Fit = EditorShortcut("Fit photo", ShortcutGroup.View, "ctrl 0")
    val Zoom100 = EditorShortcut("Zoom to 100%", ShortcutGroup.View, "ctrl 1")
    val ZoomIn = EditorShortcut("Zoom in", ShortcutGroup.View, "UP", "ctrl EQUALS")
    val ZoomOut = EditorShortcut("Zoom out", ShortcutGroup.View, "DOWN", "ctrl MINUS")
    val CycleZoom = EditorShortcut("Toggle Fit and 100%", ShortcutGroup.View, "SPACE")
    val Fullscreen = EditorShortcut("Toggle photo fullscreen", ShortcutGroup.View, "F")
    val Before = EditorShortcut("Toggle before and after", ShortcutGroup.View, "released B")

    val Sources = EditorShortcut("Show sources", ShortcutGroup.Panels, "L")
    val Info = EditorShortcut("Show photo info", ShortcutGroup.Panels, "I")
    val Exif = EditorShortcut("Show extended EXIF", ShortcutGroup.Panels, "T")
    val Export = EditorShortcut("Show export", ShortcutGroup.Panels, "E")
    val Crop = EditorShortcut("Toggle crop", ShortcutGroup.Panels, "R")
    val Masks = EditorShortcut("Show local masks", ShortcutGroup.Panels, "M")
    val Presets = EditorShortcut("Show presets", ShortcutGroup.Panels, "P")
    val LibraryDock = EditorShortcut("Toggle the editor's left sidebar", ShortcutGroup.Panels, "ctrl shift B", "released F7")
    val AdjustmentsDock = EditorShortcut("Toggle adjustments sidebar", ShortcutGroup.Panels, "D", "ctrl B", "released F8")
    val Filmstrip = EditorShortcut("Toggle filmstrip", ShortcutGroup.Panels, "ctrl J", "released F6")

    val all = listOf(OpenFolder, OpenPhoto, ToggleGallery, SelectAll, FindPhotos, CopyPath, Settings, PreviousPhoto,
        NextPhoto) + Rating + listOf(Pick, Reject, Unflag, Trash) + ColorLabels + listOf(Save, Undo, Redo, Copy, Paste,
        RotateLeft, RotateRight, Fit, Zoom100, ZoomIn, ZoomOut, CycleZoom, Fullscreen, Before, Sources, Info, Exif,
        Export, Crop, Masks, Presets, LibraryDock, AdjustmentsDock, Filmstrip)
}

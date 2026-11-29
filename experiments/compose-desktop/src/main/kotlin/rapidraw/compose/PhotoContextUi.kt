package rapidraw.compose

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.DefaultContextMenuRepresentation
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container

internal val LocalPhotoContext = staticCompositionLocalOf<PhotoContextUi> { error("No photo context in this window.") }

internal class PhotoContextUi(private val state: EditorState, private val export: ExportUi) {
    internal enum class Action { Organization, Tags, Albums, CopyEdits, PasteEdits, RemoveCopy, CameraDefaults }
    internal data class Request(val action: Action, val photos: List<Photo>)

    var request by mutableStateOf<Request?>(null)
        private set
    val enabled get() = !state.cropping && !state.catalogImporting

    fun dismiss() {
        request = null
    }

    fun copy(photo: Photo) {
        request = Request(Action.CopyEdits, listOf(photo))
    }

    fun paste(photos: List<Photo>) {
        request = Request(Action.PasteEdits, photos)
    }

    fun items(photo: Photo, open: () -> Unit): List<ContextMenuItem> {
        val selected = when {
            !state.libraryVisible -> emptyList()
            state.semantic.visible -> emptyList()
            state.catalogue.scope != null -> state.catalogue.selection
            else -> state.markedPhotos
        }
        val photos = if (selected.any { it.id == photo.id }) selected else listOf(photo)
        return buildList {
            if (photo.available) add(ContextMenuItem("Open in editor", open))
            if (state.canModifyPhotos(photos)) {
                add(ContextMenuItem("Rating, flag and color…") { request = Request(Action.Organization, photos) })
                add(ContextMenuItem("Edit tags…") { request = Request(Action.Tags, photos) })
                if (photos.any { it.catalogVersion != null } && state.catalogue.albums.isNotEmpty()) {
                    add(ContextMenuItem("Add to or remove from album…") { request = Request(Action.Albums, photos) })
                }
                add(ContextMenuItem("Copy edits…  (${EditorShortcuts.Copy.hint})") { copy(photo) })
                if (state.copiedEdits != null) {
                    add(ContextMenuItem("Paste edits…  (${EditorShortcuts.Paste.hint})") { paste(photos) })
                }
            }
            if (state.canCreateCopyOf(photo)) add(ContextMenuItem("Create virtual copy") { state.createVirtualCopy(photo) })
            if (state.canRemoveCopyOf(photo)) {
                add(ContextMenuItem("Remove virtual copy…") { request = Request(Action.RemoveCopy, listOf(photo)) })
            }
            if (photo.available && photo.catalogVersion != null && state.libraryVisible) {
                add(ContextMenuItem("Find similar") { state.semantic.findSimilar(photo.id) })
            }
            if (photo.available) add(ContextMenuItem("Show in file manager") { state.revealInFileManager(photo.path) })
            if (photo.editable) {
                add(ContextMenuItem("Camera defaults…") { request = Request(Action.CameraDefaults, listOf(photo)) })
            }
            if (state.canExport(photos)) add(ContextMenuItem("Export…") { export.open(photos) })
        }
    }
}

@Composable
internal fun PhotoContextArea(photo: Photo, open: () -> Unit, content: @Composable () -> Unit) {
    val context = LocalPhotoContext.current
    WorkspaceContextArea({ context.items(photo, open) }, context.enabled, content)
}

@Composable
internal fun WorkspaceContextArea(items: () -> List<ContextMenuItem>, enabled: Boolean = true, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = remember(colors) {
        DefaultContextMenuRepresentation(colors.surfaceVariant, colors.onSurface,
            colors.primary.copy(alpha = 0.18f), colors.onSurfaceVariant)
    }
    CompositionLocalProvider(LocalContextMenuRepresentation provides style) {
        ContextMenuArea(items = items, enabled = enabled, content = content)
    }
}

@Composable
internal fun PhotoContextDialogs(state: EditorState, context: PhotoContextUi, viewport: Container) {
    val request = context.request ?: return
    val photos = request.photos
    val ids = photos.map(Photo::id)
    when (request.action) {
        PhotoContextUi.Action.Organization -> {
            val currentRating = photos.map(state::ratingOf).distinct().singleOrNull()
            val currentFlag = photos.map(state::flagOf).distinct().singleOrNull()
            val currentColor = photos.map { state.organizationOf(it).color }.distinct().singleOrNull()
            AlertDialog(onDismissRequest = context::dismiss,
                title = { PanelTitle(photos.singleOrNull()?.name ?: "${photos.size} photos") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Detail("Rating")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (stars in 0..5) {
                                Action(if (stars == 0) "0" else "$stars★", {
                                    state.ratePhotos(ids, stars)
                                    context.dismiss()
                                }, selected = currentRating == stars, enabled = state.canModifyPhotos(photos),
                                    description = "Rate $stars out of 5")
                            }
                        }
                        Detail("Flag")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (flag in PhotoFlag.entries) Action(flag.label, {
                                state.flagPhotos(ids, flag)
                                context.dismiss()
                            }, selected = currentFlag == flag, enabled = state.canModifyPhotos(photos))
                        }
                        Detail("Color label")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            for (label in PhotoColorLabel.entries) Action(label.label, {
                                state.labelPhotos(ids, label)
                                context.dismiss()
                            }, selected = currentColor == label, enabled = state.canModifyPhotos(photos))
                        }
                    }
                },
                confirmButton = { Action("Close", context::dismiss) },
                containerColor = MaterialTheme.colorScheme.surface,
            )
        }
        PhotoContextUi.Action.Tags -> {
            val current = photos.singleOrNull()?.let(state::organizationOf)?.tags.orEmpty()
            EditTagsDialog(state, TagEditor(ids, current), context::dismiss)
        }
        PhotoContextUi.Action.CopyEdits -> TransferDialog(state, EditDialog.Copy, sourcePhoto = photos.single(), close = context::dismiss)
        PhotoContextUi.Action.PasteEdits -> TransferDialog(state, EditDialog.Paste, targetPhotos = photos, close = context::dismiss)
        PhotoContextUi.Action.CameraDefaults -> CameraDefaultsDialog(state, viewport, close = context::dismiss)
        PhotoContextUi.Action.Albums -> {
            val browser = state.catalogue
            val active = browser.activeAlbum
            AlertDialog(onDismissRequest = context::dismiss,
                title = { PanelTitle("Albums") },
                text = {
                    Column(Modifier.heightIn(max = 270.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (active != null) Action("Remove from ${active.name}", {
                            browser.changeMembership(active.id, photos, add = false)
                            context.dismiss()
                        }, enabled = !browser.albumBusy)
                        for (album in browser.albums) {
                            if (album.id == active?.id) continue
                            Action("Add to ${album.name}", {
                                browser.changeMembership(album.id, photos, add = true)
                                context.dismiss()
                            }, enabled = !browser.albumBusy)
                        }
                    }
                },
                confirmButton = { Action("Cancel", context::dismiss) },
                containerColor = MaterialTheme.colorScheme.surface,
            )
        }
        PhotoContextUi.Action.RemoveCopy -> {
            val photo = photos.single()
            AlertDialog(onDismissRequest = context::dismiss,
                title = { PanelTitle("Remove virtual copy?") },
                text = { Text("This removes the saved edits for ${photo.name}.") },
                dismissButton = { Action("Cancel", context::dismiss) },
                confirmButton = {
                    Action("Remove copy", {
                        state.removeVirtualCopy(photo)
                        context.dismiss()
                    }, enabled = state.canRemoveCopyOf(photo))
                },
                containerColor = MaterialTheme.colorScheme.surface,
            )
        }
    }
}

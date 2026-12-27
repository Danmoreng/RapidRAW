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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container

internal val LocalPhotoContext = staticCompositionLocalOf<PhotoContextUi> { error("No photo context in this window.") }

internal class PhotoContextUi(private val state: EditorState, private val export: ExportUi, private val revealSidebar: () -> Unit) {
    internal enum class Action { Organization, Tags, Albums, CopyEdits, PasteEdits, TransferOptions, Batch, RemoveCopy, Trash, CameraDefaults }
    internal data class Request(val action: Action, val photos: List<Photo>, val source: Photo? = null)

    var request by mutableStateOf<Request?>(null)
        private set
    val enabled get() = !state.cropping && !state.catalogImporting
    val sidebarRequest get() = request?.takeUnless { confirmingRemoval }
    val confirmingRemoval get() = request?.action == Action.RemoveCopy || request?.action == Action.Trash

    fun dismiss() {
        request = null
    }

    fun copy(photo: Photo) {
        open(Action.CopyEdits, listOf(photo))
    }

    fun paste(photos: List<Photo>) {
        open(Action.PasteEdits, photos)
    }

    fun editTags(photos: List<Photo>) {
        open(Action.Tags, photos)
    }

    fun trash(clicked: Photo? = null) {
        if (confirmingRemoval) return
        val targets = state.trashTargets(clicked)
        if (targets.isNotEmpty()) open(Action.Trash, targets)
        else state.showNotice("Select available original photos to move them to the trash.")
    }

    private fun open(action: Action, photos: List<Photo>, source: Photo? = null) {
        request = Request(action, photos, source)
        if (!confirmingRemoval) revealSidebar()
    }

    fun editItems(photo: Photo, targets: List<Photo>): List<ContextMenuItem> {
        if (!state.canModifyPhotos(listOf(photo))) return emptyList()
        return buildList {
            add(ContextMenuItem("Copy edits") {
                dismiss()
                state.copyStandardEdits(photo)
            })
            if (state.copiedEdits != null && state.canModifyPhotos(targets)) {
                add(ContextMenuItem("Paste edits") {
                    dismiss()
                    state.copiedEdits?.let { state.applyEdits(it, targets, "Paste edits") }
                })
            }
            add(ContextMenuItem("Transfer options…") { open(Action.TransferOptions, targets, source = photo) })
        }
    }

    fun items(photo: Photo, open: () -> Unit): List<ContextMenuItem> {
        val selected = when {
            !state.libraryVisible -> emptyList()
            state.semantic.visible -> emptyList()
            state.usesCatalogueResults -> state.catalogue.selection
            else -> state.markedPhotos
        }
        val photos = if (selected.any { it.id == photo.id }) selected else listOf(photo)
        val marked = if (state.libraryVisible) selected else state.markedPhotos
        val editTargets = if (marked.any { it.id == photo.id }) marked else listOf(photo)
        return buildList {
            if (photo.available) add(ContextMenuItem("Open in editor", open))
            if (state.canModifyPhotos(photos)) {
                add(ContextMenuItem("Rating, flag and color…") { open(Action.Organization, photos) })
                add(ContextMenuItem("Edit tags…") { editTags(photos) })
                if (photos.any { it.catalogVersion != null } && state.catalogue.albums.isNotEmpty()) {
                    add(ContextMenuItem("Add to or remove from album…") { open(Action.Albums, photos) })
                }
            }
            addAll(editItems(photo, editTargets))
            if (editTargets.size > 1 && state.canModifyPhotos(editTargets)) {
                add(ContextMenuItem("Quick edits for ${editTargets.size} photos…") { open(Action.Batch, editTargets) })
            }
            if (state.canCreateCopyOf(photo)) add(ContextMenuItem("Create virtual copy") { state.createVirtualCopy(photo) })
            if (state.canRemoveCopyOf(photo)) {
                add(ContextMenuItem("Remove virtual copy…") { open(Action.RemoveCopy, listOf(photo)) })
            }
            if (photo.available && photo.catalogVersion != null && state.libraryVisible) {
                add(ContextMenuItem("People in this photo…") {
                    state.showPeople(PeoplePage(variant = photo.catalogVersion.variant, filename = photo.name))
                })
                add(ContextMenuItem("Find similar") { state.semantic.findSimilar(photo.id) })
            }
            if (photo.available) add(ContextMenuItem("Show in file manager") { state.revealInFileManager(photo.path) })
            if (photo.editable) {
                add(ContextMenuItem("Camera defaults…") { open(Action.CameraDefaults, listOf(photo)) })
            }
            if (state.canExport(photos)) add(ContextMenuItem("Export…") {
                dismiss()
                export.open(photos)
            })
            if (state.trashTargets(photo).isNotEmpty()) add(ContextMenuItem("Move to trash…") { trash(photo) })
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
internal fun PhotoContextPanel(
    state: EditorState, context: PhotoContextUi, request: PhotoContextUi.Request, viewport: Container, modifier: Modifier,
) {
    val photos = request.photos
    val ids = photos.map(Photo::id)
    key(request) {
        Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (request.action) {
                PhotoContextUi.Action.Organization -> {
                    val currentRating = photos.map(state::ratingOf).distinct().singleOrNull()
                    val currentFlag = photos.map(state::flagOf).distinct().singleOrNull()
                    val currentColor = photos.map { state.organizationOf(it).color }.distinct().singleOrNull()
                    val editable = state.canModifyPhotos(photos)
                    PanelTitle(photos.singleOrNull()?.name ?: "${photos.size} photos")
                    Detail("Rating")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (stars in 0..5) {
                            Action(if (stars == 0) "0" else "$stars★", { state.ratePhotos(ids, stars) },
                                selected = currentRating == stars, enabled = editable, description = "Rate $stars out of 5")
                        }
                    }
                    Detail("Flag")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (flag in PhotoFlag.entries) {
                            Action(flag.label, { state.flagPhotos(ids, flag) }, selected = currentFlag == flag, enabled = editable)
                        }
                    }
                    Detail("Color label")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (label in PhotoColorLabel.entries) {
                            Action(label.label, { state.labelPhotos(ids, label) }, selected = currentColor == label, enabled = editable)
                        }
                    }
                    Action("Close", context::dismiss)
                }
                PhotoContextUi.Action.Tags -> {
                    val current = photos.singleOrNull()?.let(state::organizationOf)?.tags.orEmpty()
                    EditTagsPanel(state, TagEditor(ids, current), context::dismiss)
                }
                PhotoContextUi.Action.CopyEdits ->
                    TransferPanel(state, EditTransferMode.Copy, photos, close = context::dismiss)
                PhotoContextUi.Action.PasteEdits ->
                    TransferPanel(state, EditTransferMode.Paste, photos, close = context::dismiss)
                PhotoContextUi.Action.TransferOptions -> {
                    val source = checkNotNull(request.source)
                    var mode by remember { mutableStateOf(EditTransferMode.Copy) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Action("Copy options", { mode = EditTransferMode.Copy }, selected = mode == EditTransferMode.Copy)
                        Action("Paste options", { mode = EditTransferMode.Paste }, selected = mode == EditTransferMode.Paste,
                            enabled = state.copiedEdits != null && state.canModifyPhotos(photos))
                    }
                    key(mode) {
                        val targets = if (mode == EditTransferMode.Copy) listOf(source) else photos
                        TransferPanel(state, mode, targets, close = context::dismiss)
                    }
                }
                PhotoContextUi.Action.Batch -> {
                    PanelTitle("Quick edits")
                    Detail("${photos.size} selected photos")
                    for (edit in BatchPhotoEdit.entries) {
                        val supported = !edit.rawOnly || photos.any { it.format == PhotoFormat.Raw }
                        Action(edit.label, {
                            state.applyBatchEdit(edit, photos)
                            context.dismiss()
                        }, enabled = supported && state.canModifyPhotos(photos))
                    }
                    Action("Cancel", context::dismiss)
                }
                PhotoContextUi.Action.CameraDefaults -> CameraDefaultsPanel(state, viewport,
                    photos.singleOrNull()?.let(state::metadataOf)?.camera, close = context::dismiss)
                PhotoContextUi.Action.Albums -> {
                    val browser = state.catalogue
                    val active = browser.activeAlbum
                    PanelTitle("Albums")
                    Detail(photos.singleOrNull()?.name ?: "${photos.size} photos")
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
                    Action("Cancel", context::dismiss)
                }
                PhotoContextUi.Action.RemoveCopy, PhotoContextUi.Action.Trash -> Unit
            }
        }
    }
}

@Composable
internal fun PhotoContextConfirmation(state: EditorState, context: PhotoContextUi) {
    if (!context.confirmingRemoval) return
    val request = context.request ?: return
    if (request.action == PhotoContextUi.Action.Trash) {
        key(request) { TrashConfirmation(state, request.photos, context::dismiss) }
        return
    }
    val photo = request.photos.single()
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

@Composable
private fun TrashConfirmation(state: EditorState, photos: List<Photo>, close: () -> Unit) {
    var plan by remember { mutableStateOf<List<EditorState.TrashFile>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var includeJpegs by remember { mutableStateOf(false) }
    LaunchedEffect(photos) {
        runCatching { state.prepareTrash(photos) }
            .onSuccess { plan = it }
            .onFailure { problem = it.message ?: "Could not check the selected files." }
    }
    val busy = state.movingToTrash
    val companions = plan.orEmpty().count { it.companionOf != null && !it.protectedCompanion }
    val kept = plan.orEmpty().filter { it.protectedCompanion }
    val count = photos.size + if (includeJpegs) companions else 0
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { PanelTitle(if (count == 1) "Move original to trash?" else "Move $count files to trash?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("These files will leave their folders. Their virtual copies will also disappear. Saved edits are kept.")
                if (companions > 0) CompactCheckOption(
                    if (companions == 1) "Also move the matching camera JPEG" else "Also move $companions matching camera JPEGs",
                    includeJpegs, { includeJpegs = it }, enabled = !busy,
                )
                Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                    if (kept.isNotEmpty()) {
                        Detail("Kept because their edits could not be verified · " + kept.joinToString { it.photo.name })
                    }
                    for (file in plan.orEmpty()) {
                        if (file.included(includeJpegs)) {
                            Text(file.photo.path.toString(), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                problem?.let { Detail(it, error = true) }
                if (plan == null && problem == null) Detail("Checking files…")
            }
        },
        dismissButton = { Action("Cancel", close, enabled = !busy) },
        confirmButton = {
            Action(if (busy) "Moving…" else "Move to trash", {
                plan?.let { state.moveToTrash(it, includeJpegs, close) }
            }, enabled = !busy && plan != null && state.canChangePhotoEdits && state.exportProgress == null)
        },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

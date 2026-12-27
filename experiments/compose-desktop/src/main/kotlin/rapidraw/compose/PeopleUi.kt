package rapidraw.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Container
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PeopleSources(state: EditorState, query: String) {
    val people = state.people
    val current = state.catalogue.scope
    val active = current?.peoplePage != null || current?.people?.isNotEmpty() == true
    val status = people.status
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Action("People", { state.showPeople() }, selected = active, modifier = Modifier.weight(1f))
        when {
            people.indexing && status != null && status.remaining > 0 -> Detail("Rechecking")
            people.indexing && status != null -> Detail("${status.done} / ${status.total}")
            status?.paused == true -> Detail("Paused")
            status != null -> Detail(people.groups.size.toString())
        }
    }
    if (query.isNotBlank()) {
        for (person in people.groups.filter { it.name?.contains(query, ignoreCase = true) == true }.take(5)) {
            Action(person.label, { state.showPersonPhotos(setOf(person.id)) }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun PersonNameMatches(state: EditorState, query: String) {
    val matches = state.people.groups.asSequence().filter { it.name?.contains(query, ignoreCase = true) == true }.take(4).toList()
    if (matches.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (person in matches) {
            Action("People · ${person.label}", {
                val scope = state.catalogue.scope
                state.searchPhotos("")
                state.filterPeople(scope?.people.orEmpty() + person.id, scope?.confirmedOnly == true)
            })
        }
    }
}

@Composable
internal fun PeopleFilters(state: EditorState, filters: CatalogFilters) {
    val groups = state.people.groups.filter { it.id in filters.people }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Action("← People", { state.showPeople() })
        groups.forEach { group ->
            Action("${group.label}  ×", { state.filterPeople(filters.people - group.id, filters.confirmedOnly) },
                selected = true, description = "Remove ${group.label} from the filter")
        }
        CompactCheckOption("Confirmed only", filters.confirmedOnly, {
            state.filterPeople(filters.people, it)
        }, modifier = Modifier)
        if (groups.size == 1) Action("Review matches", { state.showPeople(PeoplePage(person = groups.single().id)) })
    }
}

@Composable
internal fun ColumnScope.PeoplePanel(state: EditorState, page: PeoplePage, viewport: Container) {
    val people = state.people
    val status = people.status
    val group = people.groups.firstOrNull { it.id == page.person }
    val overview = page.variant == null && page.person == null && page.queue == null
    val title = when {
        page.queue == PeopleQueue.Review -> "Review suggestions"
        page.queue == PeopleQueue.Hidden -> "Hidden detections"
        page.inPhoto -> "Faces in ${page.filename}"
        page.suggestions -> "Possible matches · ${group?.label.orEmpty()}"
        group != null -> group.label
        else -> "People"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val backToPhoto = page.person != null && page.variant != null && !page.suggestions
        Action(if (backToPhoto) "← Faces in photo" else "←", {
            if (overview) state.showPersonPhotos(emptySet()) else state.showPeople(page.parent())
        }, description = when {
            overview -> "All catalogued photos"
            backToPhoto -> "Back to ${page.filename}"
            else -> "Back to people"
        })
        Text(title, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (group != null) Action("Show photos · ${group.count}", { state.showPersonPhotos(setOf(group.id)) }, primary = true)
        if (overview && status != null) IndexControls(people, status)
    }
    people.error?.let { problem ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Action("Reload", { people.open() }, enabled = !people.busy)
            Detail(problem, error = true)
        }
    }
    val model = PhotoModel.People
    val ready = state.photoModelReady(model) && state.photoModelRuntimeReady
    if (!ready) {
        when {
            !state.photoModelRuntimeReady -> Detail("ONNX Runtime is unavailable.", error = true)
            state.photoModelDownloading == model -> {
                Detail("Downloading people models · ${(state.photoModelProgress?.downloaded ?: 0L) / 1_000_000} MB")
                Action("Pause download", state::pausePhotoModelDownload)
            }
            else -> Action("Download people models · ${state.photoModelMegabytes(model)} MB",
                { state.downloadPhotoModel(model) }, enabled = state.photoModelDownloading == null)
        }
        state.photoModelError(model)?.let { Detail(it, error = true) }
    }
    if (status == null) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PanelTitle("Find people across this catalogue")
            Detail("RapidRAW groups similar faces on this device. Names, face crops and recognition data stay in a separate local index, outside photo files, exports and catalogue backups.")
            Detail("Your confirmations and corrections improve suggestions for existing and new photos. You can pause analysis or delete the entire index at any time.")
            Action("Enable People for this catalogue", { people.open(enable = true) },
                enabled = ready && !people.busy && people.error == null, primary = true)
        }
        return
    }
    if (overview || people.indexing || status.paused) {
        val summary = when {
            status.paused -> "Paused"
            people.indexing && status.remaining > 0 -> "Rechecking matches · ${status.remaining} left"
            people.indexing -> "Analyzing locally"
            status.total == 0 -> "No catalogued photos"
            status.pending > 0 -> "Waiting"
            else -> "Local index"
        }
        val offline = if (status.offline > 0) " · ${status.offline} offline" else ""
        Detail("$summary · ${status.done} / ${status.total} photos · ${status.faces} faces$offline")
        if (people.indexing && status.total > 0) {
            val progress = if (status.remaining > 0) 1f - status.remaining.toFloat() / (status.faces + status.hidden)
                else (status.done + status.failed).toFloat() / status.total
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(3.dp))
        }
        if (status.failed > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Action("Retry ${status.failed} failed", { people.sync(retry = true) }, enabled = !people.busy)
                Text(status.failure.orEmpty(), color = MaterialTheme.colorScheme.error, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (state.folder != null && state.catalogRoot == null && overview) {
        Action("Review current folder for import…", {
            state.showPersonPhotos(emptySet())
            state.planCatalogImport()
            state.showCatalog(true)
        }, enabled = !state.catalogImporting)
    }
    key(page) {
        when {
            overview -> PeopleOverview(state)
            page.inPhoto || group != null || page.queue != null -> FaceReview(state, page, group, viewport)
            else -> Detail("This group no longer contains any faces.")
        }
    }
}

@Composable
private fun IndexControls(people: PeopleBrowser, status: PeopleStatus) {
    var deleting by remember { mutableStateOf(false) }
    if (status.paused) Action("Resume", { people.pause(false) }, enabled = !people.busy, primary = true)
    else Action("Pause", { people.pause(true) }, enabled = !people.busy)
    if (!people.indexing) Action("Refresh", { people.sync() }, enabled = !people.busy)
    Action("Delete index…", { deleting = true }, enabled = !people.busy)
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete people index?") },
        text = { Text("All local names, face crops, recognition data and corrections for this catalogue will be removed. Photos, edits and tags will stay intact.") },
        confirmButton = { Action("Delete index", { deleting = false; people.clear() }, enabled = !people.busy) },
        dismissButton = { Action("Cancel", { deleting = false }) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

private fun Set<Long>.toggle(id: Long) = if (id in this) this - id else this + id

@Composable
private fun ColumnScope.PeopleOverview(state: EditorState) {
    val people = state.people
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<Long>()) }
    var unnamed by remember { mutableStateOf(false) }
    var merging by remember { mutableStateOf(false) }
    val groups = remember(people.groups, query, unnamed) {
        people.groups.filter { (!unnamed || it.name == null) && it.label.contains(query.trim(), ignoreCase = true) }
    }
    val chosen = people.groups.filter { it.id in selected }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CompactTextField(query, { query = it }, "Find a person", Modifier.width(200.dp))
        Action("Unnamed", { unnamed = !unnamed }, selected = unnamed)
        if (chosen.isEmpty()) {
            val status = people.status
            if (status != null && status.review > 0) Action("Review suggestions · ${status.review}",
                { state.showPeople(PeoplePage(queue = PeopleQueue.Review)) }, primary = true)
            if (status != null && status.hidden > 0) Action("Hidden · ${status.hidden}",
                { state.showPeople(PeoplePage(queue = PeopleQueue.Hidden)) })
        } else {
            val label = if (chosen.size == 1) "Show photos" else "Together · ${chosen.size}"
            Action(label, { state.showPersonPhotos(chosen.mapTo(linkedSetOf(), PersonGroup::id)) }, primary = true)
            if (chosen.size == 2) Action("Merge groups…", { merging = true }, enabled = !people.busy)
            Action("Clear selection", { selected = emptySet() })
        }
    }
    if (merging && chosen.size == 2) {
        val keep = chosen.first()
        val other = chosen.last()
        AlertDialog(
            onDismissRequest = { merging = false },
            title = { Text("Merge these groups?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Portrait(people, other.cover)
                        Portrait(people, keep.cover)
                    }
                    Text("Merge “${other.label}” into “${keep.label}” and confirm these two faces? This replaces exclusions between the groups. Other unconfirmed faces stay suggestions.")
                }
            },
            confirmButton = { Action("Merge", {
                merging = false
                people.merge(other, keep) { selected = emptySet() }
            }, enabled = !people.busy, primary = true) },
            dismissButton = { Action("Cancel", { merging = false }) },
            containerColor = MaterialTheme.colorScheme.surface,
        )
    }
    if (groups.isEmpty()) {
        if (!people.indexing) Detail(if (people.groups.isEmpty()) "No faces found in indexed photos." else "No matching people.")
        return
    }
    FaceGrid(groups, PersonGroup::id) { group ->
        val checked = group.id in selected
        FaceCard(people, group.cover, group.label, checked, {
            state.showPeople(PeoplePage(person = group.id))
        }, round = true) {
            val unit = if (group.count == 1) "photo" else "photos"
            Detail("${group.count} $unit" + if (group.confirmed > 0) " · ${group.confirmed} confirmed" else "")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                CompactCheckOption("Select", checked, { selected = selected.toggle(group.id) }, modifier = Modifier)
                Action("Photos", { state.showPersonPhotos(setOf(group.id)) }, horizontalPadding = 5.dp)
            }
        }
    }
}

@Composable
private fun ColumnScope.FaceReview(state: EditorState, page: PeoplePage, group: PersonGroup?, viewport: Container) {
    val people = state.people
    var selected by remember { mutableStateOf(setOfNotNull(page.anchor)) }
    val result by produceState<Result<List<PersonFace>>?>(null, people.revision) {
        value = runCatching { people.faces(page) }
    }
    val loaded = result
    if (loaded == null) {
        Detail("Reading faces…")
        return
    }
    val faces = loaded.getOrElse {
        Detail(it.message ?: "Could not read faces.", error = true)
        return
    }
    val marked = faces.filter { it.id in selected }
    val enabled = !people.busy
    if (group != null && !page.suggestions) {
        var name by remember(group.name) { mutableStateOf(group.name.orEmpty()) }
        val anchor = marked.singleOrNull()?.id ?: group.cover
        val canSave = enabled && name.isNotBlank() && name.trim() != group.name && name.length <= 96 &&
            (group.name != null || marked.size <= 1)
        val save = { people.name(group, anchor, name) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CompactTextField(name, { name = it }, "Name", Modifier.width(220.dp).onPreviewKeyEvent {
                if (canSave && it.type == KeyEventType.KeyDown && it.key == Key.Enter) {
                    save()
                    true
                } else false
            }, placeholder = "Name this person")
            Action(if (group.name == null) "Save name" else "Rename", save, enabled = canSave, primary = true)
            if (group.name != null) {
                Action("Remove name", { people.name(group, anchor, "") }, enabled = enabled)
                Action("Find more matches", { state.showPeople(page.copy(suggestions = true)) }, enabled = enabled && group.confirmed > 0)
            }
        }
        if (group.name != null && group.confirmed == 0) Detail("No confirmed face for this name. New matches are paused.")
        if (group.name == null && marked.size > 1 && name.isNotBlank()) Detail("Select a single face to name this person.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val pending = faces.filterNot { it.confirmed }
            Action("Select unconfirmed · ${pending.size}", { selected = pending.mapTo(linkedSetOf(), PersonFace::id) },
                enabled = pending.isNotEmpty())
            if (marked.isNotEmpty()) {
                val ids = marked.mapTo(linkedSetOf(), PersonFace::id)
                fun apply(decision: FaceDecision) = people.review(group.id, ids, decision) { selected = emptySet() }
                Action("Confirm · ${ids.size}", { apply(FaceDecision.Confirm) },
                    enabled = enabled && marked.any { !it.confirmed }, primary = true)
                Action("Separate · ${ids.size}", { apply(FaceDecision.Separate) },
                    enabled = enabled && ids.size < faces.size)
                Action("Not a face · ${ids.size}", { apply(FaceDecision.Hide) }, enabled = enabled)
                if (marked.size == 1) MoveFaceMenu(people, marked.single(), viewport) { selected = emptySet() }
                key(ids) { RemoveFaces(people, ids.size) { apply(FaceDecision.Remove) } }
                Action("Clear selection", { selected = emptySet() })
            }
        }
    }
    if (faces.isEmpty()) {
        Detail(when {
            page.queue == PeopleQueue.Hidden -> "No hidden detections."
            page.queue == PeopleQueue.Review && people.status?.paused == true -> "No pending suggestions. Analysis is paused."
            page.queue == PeopleQueue.Review && people.status?.remaining != 0 -> "Checking for more matches…"
            page.queue == PeopleQueue.Review || page.suggestions -> "No additional matches to review."
            people.indexing -> "No faces available yet. Analysis is still running."
            else -> "No indexed faces in this photo."
        })
        return
    }
    var uncertainOnly by remember { mutableStateOf(false) }
    val uncertain = if (page.queue == PeopleQueue.Review) faces.filter { it.uncertain } else emptyList()
    if (uncertain.isNotEmpty() && uncertain.size < faces.size) {
        Action("Uncertain only · ${uncertain.size}", { uncertainOnly = !uncertainOnly }, selected = uncertainOnly)
    }
    if (page.queue == PeopleQueue.Hidden && marked.isNotEmpty()) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Action("Restore selected · ${marked.size}", {
                people.restore(marked.mapTo(linkedSetOf(), PersonFace::id)) { selected = emptySet() }
            }, enabled = enabled, primary = true)
            Action("Clear selection", { selected = emptySet() })
        }
    }
    val labels = if (page.inPhoto || page.queue == PeopleQueue.Review) people.groups.associateBy(PersonGroup::id) else emptyMap()
    FaceGrid(if (uncertainOnly && uncertain.isNotEmpty()) uncertain else faces, PersonFace::id) { face ->
        val person = labels[face.person]
        val target = if (page.suggestions) group else labels[face.target]
        val toggle = { selected = selected.toggle(face.id) }
        val view = { state.showPeople(page.copy(person = face.person, anchor = face.id)) }
        val open = { people.original(face.variant, state::openCataloguePhoto) }
        val title = when {
            page.inPhoto -> person?.matchLabel(face.confirmed) ?: face.file
            page.queue == PeopleQueue.Review && target != null -> "${target.label}?"
            else -> face.file
        }
        val click = when {
            page.inPhoto -> view
            page.suggestions || page.queue == PeopleQueue.Review -> open
            else -> toggle
        }
        FaceCard(people, face.id, title, face.id in selected, click) {
            when {
                page.inPhoto -> Action(if (person?.name != null) "Review" else "Name person", view)
                page.queue == PeopleQueue.Hidden -> {
                    Detail(if (face.hidden == "manual") "Not a face" else "Hidden automatically")
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Action("Restore", { people.restore(setOf(face.id)) { selected = selected - face.id } },
                            enabled = enabled, primary = true)
                        Action("Open", open, enabled = !state.catalogImporting)
                    }
                    RemoveFaces(people, 1) {
                        people.review(face.person, setOf(face.id), FaceDecision.Remove) { selected = selected - face.id }
                    }
                }
                page.suggestions || page.queue == PeopleQueue.Review -> {
                    if (target != null) {
                        val assigned = target.id == face.person
                        if (!page.suggestions) {
                            Text(face.file, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                            Detail(when {
                                assigned -> "Check assignment"
                                face.uncertain -> "Uncertain match"
                                else -> "New match"
                            })
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Action(if (assigned) "Confirm" else "Add", {
                                if (assigned) people.review(face.person, setOf(face.id), FaceDecision.Confirm) {}
                                else people.move(face, target.id)
                            }, enabled = enabled, primary = true, horizontalPadding = 5.dp)
                            Action(if (assigned) "Separate" else "Not a match", {
                                if (assigned) people.review(face.person, setOf(face.id), FaceDecision.Separate) {}
                                else people.reject(face, target.id)
                            }, enabled = enabled, horizontalPadding = 5.dp)
                        }
                    }
                }
                else -> {
                    Detail(when {
                        face.confirmed -> "Confirmed"
                        face.uncertain -> "Uncertain match"
                        else -> "Suggested"
                    })
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        CompactCheckOption("Select", face.id in selected, { toggle() }, modifier = Modifier)
                        Action("Open", open, enabled = !state.catalogImporting)
                    }
                }
            }
            if (page.inPhoto || page.suggestions || page.queue == PeopleQueue.Review) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (page.queue == PeopleQueue.Review) MoveFaceMenu(people, face, viewport, face.target) {}
                    Action("Not a face", { people.review(face.person, setOf(face.id), FaceDecision.Hide) {} }, enabled = enabled)
                }
            }
        }
    }
}

@Composable
private fun RemoveFaces(people: PeopleBrowser, count: Int, remove: () -> Unit) {
    var removing by remember { mutableStateOf(false) }
    Action("Remove from index…", { removing = true }, enabled = !people.busy)
    if (removing) AlertDialog(
        onDismissRequest = { removing = false },
        title = { Text("Remove from People?") },
        text = { Text("Permanently remove $count detection${if (count == 1) "" else "s"} and forget the associated crops, recognition data and corrections. Original photos stay untouched.") },
        confirmButton = { Action("Remove", { removing = false; remove() }, enabled = !people.busy) },
        dismissButton = { Action("Cancel", { removing = false }) },
        containerColor = MaterialTheme.colorScheme.surface,
    )
}

@Composable
private fun MoveFaceMenu(people: PeopleBrowser, face: PersonFace, viewport: Container, suggested: Long? = null, done: () -> Unit) {
    val others = remember(people.groups, face.person, suggested) {
        people.groups.filter { it.name != null && it.id != face.person && it.id != suggested }
    }
    if (others.isEmpty()) return
    var open by remember(face.id) { mutableStateOf(false) }
    Box {
        Action("Move to ▾", { open = true }, enabled = !people.busy)
        EditorDropdown(open, { open = false }, viewport, Modifier.width(230.dp)) {
            for (target in others) EditorDropdownItem(target.label, selected = false) {
                open = false
                people.move(face, target.id, done)
            }
        }
    }
}

@Composable
private fun <T> ColumnScope.FaceGrid(entries: List<T>, id: (T) -> Long, card: @Composable (T) -> Unit) {
    val grid = rememberLazyGridState()
    Box(Modifier.fillMaxWidth().weight(1f)) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(166.dp), state = grid, modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(end = 10.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(entries, key = { id(it) }) { card(it) }
        }
        VerticalScrollbar(rememberScrollbarAdapter(grid), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

@Composable
private fun Portrait(people: PeopleBrowser, id: Long, round: Boolean = true) {
    val mask = if (round) CircleShape else RoundedCornerShape(8.dp)
    val bitmap by produceState<ImageBitmap?>(null, id) {
        value = null
        val bytes = runCatching { people.thumbnail(id) }.getOrNull()
        if (bytes != null) value = withContext(Dispatchers.Default) {
            org.jetbrains.skia.Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
        }
    }
    Box(Modifier.size(112.dp).clip(mask).background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let { Image(it, null, modifier = Modifier.size(112.dp)) }
    }
}

@Composable
private fun FaceCard(
    people: PeopleBrowser, id: Long, title: String, checked: Boolean, click: () -> Unit,
    round: Boolean = false, actions: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(if (checked) colors.primary.copy(alpha = 0.12f) else colors.background)
            .border(1.dp, if (checked) colors.primary else colors.outlineVariant, shape)
            .clickable(role = Role.Button, onClick = click).semantics { selected = checked }.padding(9.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Portrait(people, id, round)
        Text(title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        actions()
    }
}

package rapidraw.compose

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.EventQueue
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal enum class PeopleQueue { Review, Hidden, Merge, Duplicates }

internal data class PeoplePage(
    val person: Long? = null, val anchor: Long? = null, val variant: Long? = null, val filename: String? = null,
    val suggestions: Boolean = false, val queue: PeopleQueue? = null,
) {
    val inPhoto get() = variant != null && person == null
    fun parent() = when {
        suggestions -> copy(suggestions = false)
        person != null -> PeoplePage(variant = variant, filename = filename)
        else -> PeoplePage()
    }
}

internal data class PersonGroup(val id: Long, val name: String?, val count: Int, val confirmed: Int, val cover: Long) {
    val label: String get() = name ?: "Person $id"
    fun matchLabel(confirmed: Boolean) = if (confirmed || name == null) label else "$label?"

    fun reference() = buildJsonObject {
        put("id", id)
        put("cover", cover)
        put("count", count)
    }
}

internal data class DuplicateGroups(val source: PersonGroup, val target: PersonGroup)

internal enum class FaceDecision { Confirm, Separate, Hide, Remove }

internal data class PersonFace(
    val id: Long, val person: Long, val confirmed: Boolean, val file: String, val variant: Long,
    val x: Float?, val y: Float?, val width: Float?, val height: Float?,
    val target: Long?, val uncertain: Boolean, val hidden: String?,
)

internal data class PeopleStatus(
    val paused: Boolean, val done: Int, val total: Int, val pending: Int, val failed: Int, val faces: Int, val failure: String?,
    val review: Int, val hidden: Int, val remaining: Int,
) {
    val offline: Int get() = total - done - failed - pending
}

private fun JsonObject.id(key: String) = getValue(key).jsonPrimitive.long

private fun JsonElement.personGroup(): PersonGroup {
    val item = jsonObject
    return PersonGroup(item.id("id"), item["name"]?.jsonPrimitive?.contentOrNull, item.getValue("count").jsonPrimitive.int,
        item["confirmed"]?.jsonPrimitive?.int ?: 0, item.id("cover"))
}

private fun JsonElement.peopleStatus(): PeopleStatus? {
    if (this == JsonNull) return null
    val item = jsonObject
    fun count(key: String) = item.getValue(key).jsonPrimitive.int
    return PeopleStatus(item.getValue("paused").jsonPrimitive.boolean, count("done"), count("total"), count("pending"),
        count("failed"), count("faces"), item["failure"]?.jsonPrimitive?.contentOrNull,
        count("review"), count("hidden"), count("remaining"))
}

internal class PeopleBrowser(
    private val catalog: Catalog, private val workers: CoroutineScope, private val catalogue: CatalogueBrowser,
    private val models: () -> Path?,
) {
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val preferredPhoto = AtomicReference<Long?>()
    private var scan: Job? = null
    private var opening: Job? = null
    private var epoch = 0
    private var syncRequested = false
    private var reviewingGroups = false
    @Volatile private var closed = false
    var status by mutableStateOf<PeopleStatus?>(null)
        private set
    var groups by mutableStateOf(emptyList<PersonGroup>())
        private set
    var selection by mutableStateOf(emptySet<Long>())
    var query by mutableStateOf("")
    var unnamedOnly by mutableStateOf(false)
    val grid = LazyGridState()
    var revision by mutableStateOf(0)
        private set
    var indexing by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private fun readGroups() = catalog.people("groups").jsonArray.map { it.personGroup() }

    private fun publish(next: PeopleStatus?, updated: List<PersonGroup>) {
        val previous = groups
        status = next
        groups = updated
        if (selection.isNotEmpty()) selection = selection.intersect(updated.mapTo(hashSetOf(), PersonGroup::id))
        revision++
        val scope = catalogue.scope
        if (scope != null) {
            val page = scope.peoplePage
            if (page?.person != null && updated.none { it.id == page.person }) {
                catalogue.browse(CatalogueScope(peoplePage = page.copy(suggestions = false).parent()))
                return
            }
            if (scope.people.any { id -> updated.none { it.id == id } }) {
                catalogue.browse(CatalogueScope(peoplePage = PeoplePage()))
                return
            }
        }
        val selected = scope?.people.orEmpty() + listOfNotNull(namedPerson(catalogue.query)?.id)
        if (selected.any { id -> previous.find { it.id == id } != updated.find { it.id == id } }) {
            if (indexing) catalogue.peopleChanged() else catalogue.invalidate()
        }
    }

    fun namedPerson(query: String): PersonGroup? {
        val name = query.trim()
        return if (name.isEmpty()) null else groups.firstOrNull { it.name?.equals(name, ignoreCase = true) == true }
    }

    private fun change(done: () -> Unit = {}, operation: () -> PeopleStatus?) {
        if (busy || closed) return
        val current = ++epoch
        scan?.cancel()
        indexing = false
        busy = true
        error = null
        workers.launch(dispatcher) {
            val result = runCatching {
                val next = operation()
                next to if (next != null) readGroups() else emptyList()
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || current != epoch) return@invokeLater
                busy = false
                result.onSuccess { (next, updated) ->
                    publish(next, updated)
                    done()
                }.onFailure { error = it.message ?: "Could not update People." }
                if (syncRequested) {
                    syncRequested = false
                    sync()
                } else start()
            }
        }
    }

    fun open(enable: Boolean = false) = change {
        catalog.people("open") {
            put("directory", composeConfigDirectory.resolve("People").toString())
            put("enable", enable)
        }.peopleStatus()
    }

    fun sync(retry: Boolean = false) {
        if (busy) {
            syncRequested = true
            return
        }
        if (status != null) change { catalog.people("sync") { put("retry", retry) }.peopleStatus() }
    }

    fun pause(paused: Boolean) = change { catalog.people("pause") { put("paused", paused) }.peopleStatus() }

    fun holdForReview(active: Boolean) {
        reviewingGroups = active
        if (active && indexing) change { catalog.people("status").peopleStatus() }
        if (!active && !busy) start()
    }

    fun clear() = change(done = {
        query = ""
        unnamedOnly = false
        grid.requestScrollToItem(0)
        catalogue.type("")
        catalogue.browse(CatalogueScope(peoplePage = PeoplePage()))
    }) {
        catalog.people("clear")
        null
    }

    fun prioritize(variant: Long) {
        preferredPhoto.set(variant)
    }

    private fun start() {
        val state = status ?: return
        if (state.paused || reviewingGroups || indexing || closed) return
        val directory = if (state.pending > 0) models() else null
        val runtime = directory?.let { onnxRuntimePath() }
        val canScan = directory != null && runtime != null
        if (!canScan && state.remaining == 0) return
        val current = epoch
        indexing = true
        scan = workers.launch(dispatcher) {
            val result = runCatching {
                var last = System.nanoTime()
                var checking = state.remaining > 0
                do {
                    ensureActive()
                    val recheck = checking
                    val variant = if (recheck) null else preferredPhoto.getAndSet(null)
                    val more = if (recheck) {
                        checking = catalog.people("recheck").jsonPrimitive.boolean
                        checking || canScan
                    } else {
                        catalog.people("step") {
                            put("models", directory.toString())
                            put("runtime", runtime.toString())
                            variant?.let { put("variant", it) }
                        }.jsonPrimitive.boolean
                    }
                    if (!more || recheck != checking || variant != null || System.nanoTime() - last > 1_000_000_000L) {
                        val next = catalog.people("status").peopleStatus()
                        val updated = readGroups()
                        last = System.nanoTime()
                        EventQueue.invokeLater {
                            if (!closed && current == epoch) publish(next, updated)
                        }
                    }
                    yield()
                } while (more)
            }
            ensureActive()
            EventQueue.invokeLater {
                if (closed || current != epoch) return@invokeLater
                indexing = false
                result.onFailure { error = it.message ?: "Could not analyze photos." }
            }
        }
    }

    private fun readFaces(page: PeoplePage): List<PersonFace> {
        val op = when {
            page.queue == PeopleQueue.Review -> "review"
            page.queue == PeopleQueue.Hidden -> "hidden"
            page.inPhoto -> "photo"
            page.suggestions -> "suggestions"
            else -> "members"
        }
        val faces = catalog.people(op) {
            page.variant?.let { put("variant", it) }
            page.person?.let { put("person", it) }
        }.jsonArray.map { entry ->
            val item = entry.jsonObject
            PersonFace(item.id("id"), item.id("person"), item.getValue("confirmed").jsonPrimitive.boolean,
                item.getValue("file").jsonPrimitive.content, item.id("variant"), item["x"]?.jsonPrimitive?.floatOrNull,
                item["y"]?.jsonPrimitive?.floatOrNull, item["width"]?.jsonPrimitive?.floatOrNull, item["height"]?.jsonPrimitive?.floatOrNull,
                item["target"]?.jsonPrimitive?.longOrNull, item["uncertain"]?.jsonPrimitive?.booleanOrNull == true,
                item["hidden"]?.jsonPrimitive?.contentOrNull)
        }
        return when {
            page.inPhoto -> faces.sortedBy(PersonFace::x)
            page.anchor != null -> faces.sortedByDescending { it.id == page.anchor }
            else -> faces
        }
    }

    private suspend fun <T> read(block: () -> T): T {
        val task = workers.async(dispatcher) { block() }
        return try {
            task.await()
        } finally {
            task.cancel()
        }
    }

    suspend fun faces(page: PeoplePage) = read { readFaces(page) }

    suspend fun duplicates() = read {
        catalog.people("duplicates").jsonArray.map { item ->
            DuplicateGroups(item.jsonObject.getValue("source").personGroup(), item.jsonObject.getValue("target").personGroup())
        }
    }

    suspend fun thumbnail(id: Long): ByteArray? = read {
        catalog.people("thumbnail") { put("face", id) }.jsonPrimitive.contentOrNull?.let(Base64.getDecoder()::decode)
    }

    fun original(variant: Long, view: (Photo) -> Unit) {
        val source = catalogue.scope
        opening?.cancel()
        opening = workers.launch(dispatcher) {
            val result = runCatching {
                val filters = CatalogFilters(null, 0, FlagFilter.All, null, CaptureMetadata())
                catalog.metadata(0, "", filters, variant).photos.singleOrNull()?.takeIf { it.available }
                    ?: error("The original photo is unavailable.")
            }
            ensureActive()
            EventQueue.invokeLater {
                if (!closed && source === catalogue.scope) result.onSuccess(view).onFailure { error = it.message }
            }
        }
    }

    private fun edit(op: String, done: () -> Unit = {}, fields: JsonObjectBuilder.() -> Unit) = change(done) {
        catalog.people(op, fields)
        catalog.people("status").peopleStatus()
    }

    fun name(group: PersonGroup, face: Long, name: String) = edit("name") {
        put("person", group.id)
        put("face", face)
        put("name", name)
    }

    fun review(person: Long, faces: Set<Long>, decision: FaceDecision, done: () -> Unit) =
        edit(decision.name.lowercase(), done) {
            put("person", person)
            put("faces", JsonArray(faces.map(::JsonPrimitive)))
        }

    fun restore(faces: Set<Long>, done: () -> Unit) = edit("restore", done) {
        put("faces", JsonArray(faces.map(::JsonPrimitive)))
    }

    fun merge(chosen: List<PersonGroup>, name: String, done: (Long?) -> Unit) {
        val ids = chosen.mapTo(hashSetOf(), PersonGroup::id)
        edit("merge", {
            selection = selection - ids
            done(groups.firstOrNull { it.id in ids }?.id)
        }) {
            put("groups", JsonArray(chosen.map(PersonGroup::reference)))
            put("name", name)
        }
    }

    fun regroup(matches: List<DuplicateGroups>, done: () -> Unit) = edit("regroup", done) {
        put("pairs", JsonArray(matches.map { match ->
            buildJsonObject {
                put("source", match.source.reference())
                put("target", match.target.reference())
            }
        }))
    }

    fun move(face: PersonFace, into: Long, done: () -> Unit = {}) = edit("move", done) {
        put("face", face.id)
        put("person", face.person)
        put("into", into)
    }

    fun reject(face: PersonFace, person: Long) = edit("reject") {
        put("face", face.id)
        put("person", person)
    }

    fun close() {
        closed = true
        scan?.cancel()
        opening?.cancel()
    }
}

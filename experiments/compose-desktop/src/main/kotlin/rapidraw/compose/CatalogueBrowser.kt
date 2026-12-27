package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.EventQueue
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class CatalogueScope(
    val album: Long? = null, val people: Set<Long> = emptySet(), val confirmedOnly: Boolean = false,
    val peoplePage: PeoplePage? = null, val folder: Path? = null,
)

internal data class VectorSearch(val directory: Path, val mode: ProcessingMode, val indexed: Int?)

internal class CatalogueBrowser(
    private val catalog: Catalog, private val semantic: SemanticSearch, private val workers: CoroutineScope,
) {
    var scope by mutableStateOf<CatalogueScope?>(null)
        private set
    var albums by mutableStateOf(emptyList<CatalogueAlbum>())
        private set
    var albumBusy by mutableStateOf(false)
        private set
    var albumError by mutableStateOf<String?>(null)
        private set
    var query by mutableStateOf("")
        private set
    var photos by mutableStateOf(emptyList<Photo>())
        private set
    var selected by mutableStateOf<Photo?>(null)
        private set
    var marked by mutableStateOf(emptySet<PhotoId>())
        private set
    var nextOffset by mutableStateOf<Int?>(null)
        private set
    var matchesPending by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set
    var searchingContent by mutableStateOf(false)
        private set
    var contentError by mutableStateOf<String?>(null)
        private set
    var contentProvider by mutableStateOf<ProviderStatus?>(null)
        private set
    var revision by mutableStateOf(0)
        private set

    private data class Query(val text: String, val filters: CatalogFilters, val revision: Int, val captureRevision: Int)

    private var request: Query? = null
    private var queryJob: Job? = null
    private var generation = 0
    private var vectorRequest: Pair<Query, VectorSearch>? = null
    private var vectorJob: Job? = null
    private var vectorGeneration = 0
    private var metadataPhotos = emptyList<Photo>()
    private var contentPhotos = emptyList<Photo>()
    private var selectionAnchor: PhotoId? = null
    private var closed = false

    val activeAlbum: CatalogueAlbum? get() = albums.firstOrNull { it.id == scope?.album }
    val selection: List<Photo>
        get() = if (marked.isEmpty()) listOfNotNull(selected) else photos.filter { it.id in marked }

    fun browse(target: CatalogueScope?) {
        if (target == scope) return
        scope = target
        select(null)
        deactivate()
    }

    fun type(text: String) {
        val next = text.take(512)
        if (next == query) return
        query = next
        deactivate()
    }

    fun invalidate() {
        revision++
    }

    fun peopleChanged() {
        val filters = request?.filters ?: return
        if (filters.people.isEmpty() || filters.confirmedOnly) return
        if (loading || marked.isNotEmpty() || metadataPhotos.size > metadataPageSize) matchesPending = true
        else invalidate()
    }

    fun refreshAlbums() = updateAlbums()

    fun createAlbum(name: String, done: () -> Unit) =
        updateAlbums(change = { catalog.createAlbum(name) }, done = done)

    fun renameAlbum(album: Long, name: String, done: () -> Unit) =
        updateAlbums(change = { catalog.renameAlbum(album, name) }, done = done)

    fun deleteAlbum(album: Long, done: () -> Unit) =
        updateAlbums(change = { catalog.deleteAlbum(album) }, done = done)

    fun changeMembership(album: Long, photos: List<Photo>, add: Boolean) {
        val ids = photos.mapNotNull { it.catalogVersion?.variant }.distinct()
        if (ids.isEmpty()) return
        updateAlbums(change = { catalog.changeAlbum(album, ids, add) })
    }

    private fun updateAlbums(change: (() -> Unit)? = null, done: () -> Unit = {}) {
        if (albumBusy) return
        albumBusy = true
        albumError = null
        workers.launch {
            val result = runCatching {
                change?.invoke()
                catalog.albums()
            }
            ensureActive()
            onEventThread {
                albumBusy = false
                result.onSuccess { updated ->
                    albums = updated
                    val current = scope?.album
                    if (current != null && updated.none { it.id == current }) browse(CatalogueScope())
                    if (change != null) invalidate()
                    done()
                }.onFailure { albumError = it.message ?: "The album could not be updated." }
            }
        }
    }

    fun search(filters: CatalogFilters, captureRevision: Int, vector: VectorSearch? = null, namedPerson: Long? = null) {
        val query = if (namedPerson == null) Query(query.trim(), filters, revision, captureRevision)
            else Query("", filters.copy(people = filters.people + namedPerson), revision, captureRevision)
        if (request != query) {
            if (request?.filters != query.filters) {
                metadataPhotos = emptyList()
                resetVectorSearch()
                publishResults()
            }
            request = query
            fetch(query, 0)
        }
        val nextVector = vector?.takeIf { query.text.isNotEmpty() }?.let { query to it }
        if (vectorRequest == nextVector) return
        resetVectorSearch()
        vectorRequest = nextVector
        publishResults()
        if (nextVector == null) return
        val expected = vectorGeneration
        searchingContent = true
        vectorJob = workers.launch {
            delay(260)
            val result = runCatching { semantic.find(query.text, null, query.filters) }
            val provider = runCatching(semantic::providerStatus).getOrNull()
            ensureActive()
            onEventThread {
                if (vectorGeneration != expected) return@onEventThread
                searchingContent = false
                contentProvider = provider
                result.onSuccess { contentPhotos = it }
                    .onFailure { contentError = it.message ?: "Could not search photo content." }
                publishResults()
            }
        }
    }

    fun loadMore() {
        if (matchesPending) return
        val query = request ?: return
        val offset = nextOffset ?: return
        if (!loading) fetch(query, offset)
    }

    private fun fetch(query: Query, offset: Int) {
        queryJob?.cancel()
        val expected = ++generation
        loading = true
        searchError = null
        if (offset == 0) {
            nextOffset = null
            matchesPending = false
        }
        queryJob = workers.launch {
            if (offset == 0) delay(180)
            val result = runCatching { catalog.metadata(offset, query.text, query.filters) }
            ensureActive()
            onEventThread {
                if (generation != expected) return@onEventThread
                loading = false
                result.onSuccess { page ->
                    metadataPhotos = if (offset == 0) page.photos else metadataPhotos + page.photos
                    nextOffset = page.nextOffset
                }.onFailure {
                    searchError = it.message ?: "The catalogue search failed."
                    if (offset == 0) metadataPhotos = emptyList()
                }
                publishResults()
            }
        }
    }

    private fun publishResults() {
        val previous = selected?.id
        photos = (metadataPhotos + contentPhotos).distinctBy(Photo::id)
        val visible = photos.mapTo(hashSetOf(), Photo::id)
        marked = marked.intersect(visible)
        selectionAnchor = selectionAnchor?.takeIf { it in visible }
        selected = photos.firstOrNull { it.id == previous }
            ?: photos.firstOrNull { it.id in marked } ?: photos.firstOrNull()
    }

    fun select(photo: Photo?, extend: Boolean = false, toggle: Boolean = false) {
        val previous = selected
        val anchor = photos.indexOfFirst { it.id == (selectionAnchor ?: previous?.id) }
        val index = photos.indexOfFirst { it.id == photo?.id }
        marked = when {
            photo == null -> emptySet()
            extend && anchor >= 0 && index >= 0 -> {
                val range = (minOf(anchor, index)..maxOf(anchor, index)).map { photos[it].id }
                if (toggle) marked + range else range.toSet()
            }
            toggle -> {
                val current = marked.ifEmpty { setOfNotNull(previous?.id) }
                if (photo.id in current) current - photo.id else current + photo.id
            }
            else -> emptySet()
        }
        selected = if (toggle && !extend && photo?.id !in marked) photos.firstOrNull { it.id in marked } else photo
        if (!extend || anchor < 0) selectionAnchor = photo?.id
    }

    fun selectAllLoaded() {
        if (loading && nextOffset == null) return
        marked = photos.mapTo(linkedSetOf(), Photo::id)
        if (selected == null) selected = photos.firstOrNull()
    }

    fun focus(photo: Photo) {
        photos.firstOrNull { it.id == photo.id }?.let { selected = it }
    }

    fun deactivate() {
        generation++
        queryJob?.cancel()
        request = null
        loading = false
        searchError = null
        nextOffset = null
        matchesPending = false
        metadataPhotos = emptyList()
        resetVectorSearch()
        publishResults()
    }

    private fun resetVectorSearch() {
        vectorGeneration++
        vectorJob?.cancel()
        vectorRequest = null
        searchingContent = false
        contentError = null
        contentProvider = null
        contentPhotos = emptyList()
    }

    private fun onEventThread(action: () -> Unit) = EventQueue.invokeLater { if (!closed) action() }

    fun close() {
        closed = true
        deactivate()
    }
}

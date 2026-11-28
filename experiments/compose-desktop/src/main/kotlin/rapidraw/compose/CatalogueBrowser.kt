package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.EventQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class CatalogueScope(val album: Long? = null)

internal class CatalogueBrowser(private val catalog: Catalog, private val workers: CoroutineScope) {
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
    var loading by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set
    var revision by mutableStateOf(0)
        private set

    private data class Query(val text: String, val filters: CatalogFilters, val revision: Int, val captureRevision: Int)

    private var request: Query? = null
    private var queryJob: Job? = null
    private var generation = 0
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
        photos = emptyList()
        nextOffset = null
    }

    fun type(text: String) {
        query = text.take(512)
    }

    fun invalidate() {
        revision++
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

    fun search(filters: CatalogFilters, captureRevision: Int) {
        val query = Query(query.trim(), filters, revision, captureRevision)
        if (request == query && searchError == null) return
        request = query
        fetch(query, 0)
    }

    fun loadMore() {
        val query = request ?: return
        val offset = nextOffset ?: return
        if (!loading) fetch(query, offset)
    }

    private fun fetch(query: Query, offset: Int) {
        queryJob?.cancel()
        val expected = ++generation
        loading = true
        searchError = null
        if (offset == 0) nextOffset = null
        queryJob = workers.launch {
            if (offset == 0) delay(180)
            val result = runCatching { catalog.metadata(offset, query.text, query.filters) }
            ensureActive()
            onEventThread {
                if (generation != expected) return@onEventThread
                loading = false
                result.onSuccess { page ->
                    val previous = selected?.id
                    photos = if (offset == 0) page.photos else (photos + page.photos).distinctBy(Photo::id)
                    nextOffset = page.nextOffset
                    val visible = photos.mapTo(hashSetOf(), Photo::id)
                    marked = marked.intersect(visible)
                    selectionAnchor = selectionAnchor?.takeIf { it in visible }
                    selected = photos.firstOrNull { it.id == previous }
                        ?: photos.firstOrNull { it.id in marked } ?: photos.firstOrNull()
                }.onFailure {
                    searchError = it.message ?: "The catalogue search failed."
                    if (offset == 0) {
                        photos = emptyList()
                        select(null)
                    }
                }
            }
        }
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
    }

    private fun onEventThread(action: () -> Unit) = EventQueue.invokeLater { if (!closed) action() }

    fun close() {
        closed = true
        deactivate()
    }
}

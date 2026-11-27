package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.EventQueue
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal class SemanticBrowser(private val search: SemanticSearch, private val workers: CoroutineScope) : AutoCloseable {
    var visible by mutableStateOf(false)
        private set
    var query by mutableStateOf("")
        private set
    var similar by mutableStateOf<PhotoId?>(null)
        private set
    var currentFolderOnly by mutableStateOf(false)
        private set
    var photoResults by mutableStateOf(emptyList<Photo>())
        private set
    var selected by mutableStateOf<Photo?>(null)
        private set
    var status by mutableStateOf<EmbeddingStatus?>(null)
        private set
    var modelDirectory by mutableStateOf<Path?>(null)
        private set
    var runtimeReady by mutableStateOf(false)
        private set
    var indexing by mutableStateOf(false)
        private set
    var pausingIndex by mutableStateOf(false)
        private set
    var preparing by mutableStateOf(false)
        private set
    var searching by mutableStateOf(false)
        private set
    var searchError by mutableStateOf<String?>(null)
        private set
    var setupError by mutableStateOf<String?>(null)
        private set
    var downloadProgress by mutableStateOf<ModelDownloadProgress?>(null)
        private set
    private var indexJob: Job? = null
    private var queryJob: Job? = null
    private var downloadJob: Job? = null
    private var generation = 0
    private var chosenPhoto: PhotoId? = null
    @Volatile private var closed = false

    fun show(show: Boolean) {
        visible = show
        if (show) refresh()
        else {
            generation++
            queryJob?.cancel()
            searching = false
        }
    }

    fun type(text: String) {
        similar = null
        query = text
        chosenPhoto = null
    }

    fun findSimilar(photo: PhotoId) {
        query = ""
        similar = photo
        chosenPhoto = null
        if (!visible) show(true)
    }

    fun limitToFolder(limit: Boolean) {
        currentFolderOnly = limit
    }

    fun select(photo: Photo) {
        chosenPhoto = photo.id
        selected = photo
    }

    fun refresh() {
        workers.launch {
            val current = runCatching { Triple(search.configuredDirectory(), search.runtime != null, search.status()) }
            onEventThread {
                current.onSuccess { (directory, available, coverage) ->
                    modelDirectory = directory
                    runtimeReady = available
                    status = coverage
                }.onFailure { setupError = it.message }
            }
        }
    }

    fun configure(directory: Path) {
        changeModel { search.selectDirectory(directory) }
    }

    fun forget() {
        changeModel(search::clearDirectory)
    }

    fun download() {
        if (preparing || indexing || searching) return
        preparing = true
        setupError = null
        downloadProgress = ModelDownloadProgress(0, 1)
        downloadJob = workers.launch {
            try {
                val path = downloadEmbeddingModel { update -> onEventThread { downloadProgress = update } }
                ensureActive()
                search.selectDirectory(path)
                onEventThread { modelDirectory = path }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onEventThread { setupError = failure.message }
            } finally {
                onEventThread {
                    downloadProgress = null
                    downloadJob = null
                    preparing = false
                }
            }
        }
    }

    fun pauseDownload() {
        downloadJob?.cancel()
    }

    private fun changeModel(operation: () -> Unit) {
        if (preparing || indexing || searching) return
        preparing = true
        setupError = null
        workers.launch {
            val result = runCatching {
                operation()
                search.configuredDirectory()
            }
            onEventThread {
                preparing = false
                result.onSuccess { modelDirectory = it }.onFailure { setupError = it.message }
            }
        }
    }

    fun index(retry: Boolean = false) {
        if (indexing || preparing || modelDirectory == null || !runtimeReady) return
        indexing = true
        setupError = null
        indexJob = workers.launch {
            try {
                if (retry) search.retry()
                val current = search.prepare()
                onEventThread { status = current }
                while (true) {
                    ensureActive()
                    val step = search.indexOne()
                    onEventThread { status = step.status }
                    if (step.busy) {
                        onEventThread { setupError = "Another RapidRAW window is indexing this catalogue." }
                        break
                    }
                    if (!step.advanced || step.status.pending == 0) break
                    yield()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onEventThread { setupError = failure.message }
            } finally {
                onEventThread {
                    indexing = false
                    pausingIndex = false
                    indexJob = null
                }
            }
        }
    }

    fun pause() {
        if (!indexing || pausingIndex) return
        pausingIndex = true
        indexJob?.cancel()
    }

    fun request(filters: SemanticFilters) {
        queryJob?.cancel()
        val request = ++generation
        val text = query.trim()
        val source = similar
        searchError = null
        if (!visible || (text.isEmpty() && source == null) || (source == null && (modelDirectory == null || !runtimeReady))) {
            photoResults = emptyList()
            selected = null
            searching = false
            return
        }
        searching = true
        queryJob = workers.launch {
            delay(260)
            val result = runCatching { search.find(text, source, filters) }
            ensureActive()
            onEventThread {
                if (generation != request) return@onEventThread
                searching = false
                result.onSuccess { photos ->
                    photoResults = photos
                    selected = photos.firstOrNull { it.id == chosenPhoto } ?: photos.firstOrNull()
                }.onFailure {
                    photoResults = emptyList()
                    selected = null
                    searchError = it.message ?: "Could not search the photo catalogue."
                }
            }
        }
    }

    private fun onEventThread(action: () -> Unit) {
        EventQueue.invokeLater { if (!closed) action() }
    }

    override fun close() {
        closed = true
        search.close()
    }
}

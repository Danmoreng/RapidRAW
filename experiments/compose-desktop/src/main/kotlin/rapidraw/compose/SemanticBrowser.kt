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
    var modelToDownload by mutableStateOf<EmbeddingPrecision?>(null)
        private set
    var actualProvider by mutableStateOf<ProviderStatus?>(null)
        private set
    var captureChoices by mutableStateOf(CaptureChoices())
        private set
    var captureRevision by mutableStateOf(0)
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
    var downloadPaused by mutableStateOf(false)
        private set
    private var indexJob: Job? = null
    private var queryJob: Job? = null
    private var downloadJob: Job? = null
    private var captureJob: Job? = null
    private var generation = 0
    private var chosenPhoto: PhotoId? = null
    private var requestedScope: Pair<Path?, Long?>? = null
    @Volatile private var closed = false

    fun show(show: Boolean) {
        if (!show && similar != null) {
            reset()
            return
        }
        visible = show
        if (show) refresh()
        else cancelQuery()
    }

    private fun cancelQuery() {
        generation++
        queryJob?.cancel()
        queryJob = null
        searching = false
    }

    fun reset() {
        cancelQuery()
        similar = null
        query = ""
        chosenPhoto = null
        selected = null
        photoResults = emptyList()
        searchError = null
        visible = false
    }

    fun type(text: String) {
        cancelQuery()
        if (similar != null) {
            photoResults = emptyList()
            selected = null
        }
        similar = null
        query = text
        chosenPhoto = null
    }

    fun findSimilar(photo: PhotoId) {
        if (visible && similar == photo) return
        cancelQuery()
        query = ""
        similar = photo
        chosenPhoto = null
        selected = null
        photoResults = emptyList()
        searchError = null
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
            val current = runCatching { search.configuration() }
            onEventThread {
                current.onSuccess(::applyConfiguration).onFailure { setupError = it.message }
            }
            val coverage = runCatching { search.status() to search.providerStatus() }
            onEventThread {
                coverage.onSuccess { (updatedStatus, provider) ->
                    status = updatedStatus
                    actualProvider = provider
                }.onFailure { setupError = it.message }
            }
        }
        if (captureJob?.isActive == true) return
        captureJob = workers.launch {
            try {
                var cursor = 0L
                while (true) {
                    ensureActive()
                    cursor = search.backfillCapture(cursor) ?: break
                    yield()
                }
                val choices = search.captureChoices()
                onEventThread {
                    captureChoices = choices
                    if (cursor != 0L) captureRevision++
                }
            } catch (failure: Exception) {
                ensureActive()
                onEventThread { setupError = failure.message }
            }
        }
    }

    fun configure(directory: Path) {
        changeModel { search.selectDirectory(directory) }
    }

    fun forget() {
        changeModel(search::clearDirectory)
    }

    fun processingChanged() {
        actualProvider = null
        refresh()
    }

    private fun applyConfiguration(configuration: SemanticConfiguration) {
        modelDirectory = configuration.directory
        runtimeReady = configuration.runtimeReady
        modelToDownload = configuration.download
    }

    fun download() {
        if (preparing || indexing || searching) return
        val precision = modelToDownload ?: return
        preparing = true
        setupError = null
        downloadPaused = false
        downloadProgress = ModelDownloadProgress(0, 0)
        downloadJob = workers.launch {
            try {
                val path = downloadEmbeddingModel(precision) { update -> onEventThread { downloadProgress = update } }
                ensureActive()
                search.selectDirectory(path, precision)
                val configuration = search.configuration()
                onEventThread {
                    actualProvider = null
                    applyConfiguration(configuration)
                    refresh()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // An interrupted HTTP read can surface as IOException or InterruptedException.
                ensureActive()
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
        val job = downloadJob ?: return
        downloadPaused = true
        job.cancel()
    }

    private fun changeModel(operation: () -> Unit) {
        if (preparing || indexing || searching) return
        preparing = true
        setupError = null
        workers.launch {
            val result = runCatching {
                operation()
                search.configuration()
            }
            onEventThread {
                preparing = false
                result.onSuccess {
                    actualProvider = null
                    applyConfiguration(it)
                    refresh()
                }.onFailure { setupError = it.message }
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
                    val provider = search.providerStatus()
                    onEventThread {
                        status = step.status
                        actualProvider = provider
                    }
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

    fun request(filters: CatalogFilters) {
        queryJob?.cancel()
        val request = ++generation
        val scope = filters.folder to filters.album
        if (scope != requestedScope) {
            requestedScope = scope
            photoResults = emptyList()
            selected = null
        }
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
            val provider = runCatching(search::providerStatus).getOrNull()
            ensureActive()
            onEventThread {
                if (generation != request) return@onEventThread
                searching = false
                actualProvider = provider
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

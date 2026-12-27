package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.awt.EventQueue
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class SeriesFace(
    val x: Float, val y: Float, val size: Float, val openness: Float, val closed: Boolean,
    val person: Long? = null, val confirmed: Boolean = false,
)

internal class SeriesShot(
    val photo: Photo,
    val group: Int,
    val score: Float,
    val faces: List<SeriesFace>,
    val jpeg: ByteArray,
) {
    val blinks = faces.count { it.closed }
}

internal class SeriesReview(
    val photos: List<Photo>,
    val fromCatalogue: Boolean,
    val models: Path?,
    private val people: PeopleBrowser? = null,
) {
    var shots by mutableStateOf<List<SeriesShot>>(emptyList())
        private set
    var failures by mutableStateOf<List<String>>(emptyList())
        private set
    var running by mutableStateOf(true)
        private set
    var provider by mutableStateOf<InferenceProvider?>(null)
        private set
    var group by mutableStateOf<Int?>(0)
        private set
    var chosen by mutableStateOf<Set<PhotoId>>(emptySet())
        private set
    private val selections = mutableMapOf<Int?, Set<PhotoId>>()
    private var work: Job? = null

    val processed get() = shots.size + failures.size
    val groups get() = shots.groupBy(SeriesShot::group)
    val ranked: List<SeriesShot>
        get() {
            val current = shots.filter { group == null || it.group == group }
            return if (running) current else current.sortedWith(compareBy<SeriesShot> { it.blinks }.thenByDescending { it.score })
        }
    val comparison get() = ranked.filter { it.photo.id in chosen }.map { it.photo }

    fun showGroup(number: Int?) {
        if (group == number) return
        if (!running) selections[group] = chosen
        group = number
        if (!running) chosen = selections[number] ?: top(3)
    }

    private fun top(count: Int) = ranked.take(count).mapTo(linkedSetOf()) { it.photo.id }

    fun chooseBest(count: Int = 3) {
        chosen = top(count)
    }

    fun toggle(photo: Photo) {
        chosen = if (photo.id in chosen) chosen - photo.id else if (chosen.size < maxComparisonPhotos) chosen + photo.id else chosen
    }

    fun stop() {
        if (!running) return
        work?.cancel()
        finish()
    }

    private fun alignPeople() {
        if (people == null) return
        val known = people.groups.filter { it.count > 1 || it.name != null }.mapTo(hashSetOf(), PersonGroup::id)
        val complete = groups.filterValues { series ->
            series.all { shot -> shot.faces.isNotEmpty() && shot.faces.all { it.person in known } }
        }
        val slots = mutableMapOf<Pair<Int, Set<Long?>>, Pair<Int, List<Long?>>>()
        val oldGroup = group
        val first = shots.firstOrNull { it.group == oldGroup }
        shots = shots.map { shot ->
            val ids = if (shot.group in complete) shot.faces.map(SeriesFace::person) else emptyList()
            val (number, order) = slots.getOrPut(shot.group to ids.toSet()) { slots.size to ids }
            if (shot === first) group = number
            val aligned = if (ids == order) shot.faces else order.map { shot.faces[ids.indexOf(it)] }
            SeriesShot(shot.photo, number, shot.score, aligned, shot.jpeg)
        }
    }

    private suspend fun associate(shot: SeriesShot): SeriesShot {
        val variant = shot.photo.catalogVersion?.variant ?: return shot
        val index = people ?: return shot
        if (shot.faces.isEmpty()) return shot
        val candidates = index.faces(PeoplePage(variant = variant)).toMutableList()
        val faces = shot.faces.map { eye ->
            fun distance(face: PersonFace): Float {
                val dx = (eye.x - checkNotNull(face.x)) / checkNotNull(face.width)
                val dy = (eye.y - checkNotNull(face.y)) / checkNotNull(face.height) + 0.12f
                return dx * dx + dy * dy
            }
            val match = candidates.minByOrNull(::distance)?.takeIf { distance(it) < 0.12f }
            if (match == null) eye else {
                candidates.remove(match)
                eye.copy(person = match.person, confirmed = match.confirmed)
            }
        }
        return SeriesShot(shot.photo, shot.group, shot.score, faces, shot.jpeg)
    }

    private fun finish() {
        alignPeople()
        val thresholds = groups.mapValues { (_, series) ->
            series.first().faces.indices.map { index ->
                val openness = series.map { it.faces[index].openness }.sorted()
                minOf(0.24f, openness[openness.size * 4 / 5] * 0.68f)
            }
        }
        shots = shots.map { shot ->
            val limits = thresholds.getValue(shot.group)
            val faces = shot.faces.mapIndexed { index, face ->
                if (!face.closed && face.openness < limits[index]) face.copy(closed = true) else face
            }
            if (faces == shot.faces) shot else SeriesShot(shot.photo, shot.group, shot.score, faces, shot.jpeg)
        }
        work = null
        running = false
        chooseBest()
    }

    fun start(scope: CoroutineScope, dispatcher: CoroutineDispatcher, frames: PreviewFrameCache, processing: ProcessingPreferences) {
        work = scope.launch(dispatcher) {
            val webGpu = onnxWebGpuPath()
            val options = buildJsonObject {
                put("requested", processing.inference(webGpu).wireName)
                webGpu?.let { put("webgpu_library", it.toString()) }
            }
            try {
                val handle = nativeImages.series_open(models?.toString(), onnxRuntimePath()?.toString(), options.toString())
                    ?: error(nativeImages.image_error() ?: "Could not start series review.")
                try {
                    RawRequest().use { request ->
                        request.update(1)
                        for (photo in photos) {
                            ensureActive()
                            val result = runCatching {
                                val (shot, provider) = analyze(handle, photo, frames, request)
                                associate(shot) to provider
                            }
                            ensureActive()
                            EventQueue.invokeLater {
                                if (!running) return@invokeLater
                                result.onSuccess { (shot, active) ->
                                    provider = active
                                    shots = shots + shot
                                }.onFailure { failures = failures + "${photo.name} · ${it.message}" }
                            }
                        }
                    }
                } finally {
                    nativeImages.series_close(handle)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                EventQueue.invokeLater {
                    if (running) failures = failures + (failure.message ?: "Could not review the series.")
                }
            } finally {
                EventQueue.invokeLater { if (running) finish() }
            }
        }
    }

    private fun analyze(
        handle: Pointer, photo: Photo, frames: PreviewFrameCache, request: RawRequest,
    ): Pair<SeriesShot, InferenceProvider?> {
        val stamp = ImageSourceStamp.read(photo.path)
        val jpeg = PointerByReference()
        fun run(raw: Pointer?) = nativeReply { output ->
            nativeImages.series_analyze(handle, photo.path.toString(), raw, jpeg, output)
        }.jsonObject
        val reply = if (photo.format == PhotoFormat.Raw) {
            val target = RawPreload(photo.path, lensCa = false)
            frames.preload(stamp, request, 1, target)
            val image = frames.overview(stamp, false) ?: frames.develop(stamp, request, 1, lensCa = false, ahead = target)
            try {
                checkNotNull(image.withFrame(::run))
            } finally {
                image.dispose()
            }
        } else run(null)
        check(PreviewFrameCache.stillCurrent(stamp)) { "Photo changed during review." }
        val bytes = jpeg.value.getByteArray(0, reply.getValue("jpegBytes").jsonPrimitive.int)
        val faces = reply.getValue("faces").jsonArray.map { item ->
            val face = item.jsonObject
            SeriesFace(face.getValue("x").jsonPrimitive.float, face.getValue("y").jsonPrimitive.float,
                face.getValue("size").jsonPrimitive.float, face.getValue("openness").jsonPrimitive.float,
                face.getValue("closed").jsonPrimitive.boolean)
        }
        val active = if (models == null) null else InferenceProvider.fromWire(
            reply.getValue("provider").jsonObject.getValue("active").jsonPrimitive.content)
        return SeriesShot(photo, reply.getValue("group").jsonPrimitive.int, reply.getValue("score").jsonPrimitive.float,
            faces, bytes) to active
    }
}

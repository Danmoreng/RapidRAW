package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class Bm3dCacheKey(val source: ImageSourceStamp, val settings: Bm3dSettings, val mode: ProcessingMode, val lensCa: Boolean)

// Match the sensor development version across preview, denoise and edited thumbnails.
internal const val RAW_DEVELOPMENT_CACHE_SUFFIX = "\nraw-development-v4"

private data class RawCacheKey(val stamp: ImageSourceStamp, val lensCa: Boolean)
internal data class RawPreload(val path: Path, val lensCa: Boolean) {
    @Volatile var rank = 0
}

private class CachedRaw(val image: DevelopedRaw, pendingWrite: Boolean) {
    val pending = AtomicBoolean(pendingWrite)
}

internal data class FrameUsage(val bytes: Long, val count: Int) {
    val mebibytes get() = bytes / (1024 * 1024)
}

internal class PreviewFrameCache(size: RawCacheSize) : AutoCloseable {
    private val directory = composeCacheDirectory.resolve("preview-frames-v1")
    private val trace = System.getenv("RAPIDRAW_COMPOSE_TRACE") != null
    private val rawMemory = FrameMemory<RawCacheKey, CachedRaw>(
        size.bytes * 3 / 4, { it.image.bytes }, { it.image.retain() }, { it.image.dispose() }, 256,
    )
    private val overviews = FrameMemory<RawCacheKey, DevelopedRaw>(
        size.bytes / 4, DevelopedRaw::bytes, DevelopedRaw::retain, DevelopedRaw::dispose, 512,
    )
    private val bm3dMemory = FrameMemory<Bm3dCacheKey, DenoisedPreview>(
        768 * mib, DenoisedPreview::bytes, DenoisedPreview::retain, DenoisedPreview::release,
    )
    // Normal shutdown drains the bounded queue, including the last frame committed to the workspace.
    private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(2)) { job ->
        Thread(job, "RapidRAW preview cache writer").apply {
            isDaemon = false
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    val fullUsage get() = rawMemory.usage
    val overviewUsage get() = overviews.usage

    fun resize(size: RawCacheSize) {
        rawMemory.resize(size.bytes * 3 / 4)
        overviews.resize(size.bytes / 4)
    }

    fun overview(stamp: ImageSourceStamp, lensCa: Boolean): DevelopedRaw? =
        overviews.acquire(RawCacheKey(stamp, lensCa))

    fun hasOverview(path: Path) = overviews.anyKey { it.stamp.source == path }

    fun canPreloadAlongside(image: DevelopedRaw) = rawMemory.fits(2L * image.sourceWidth * image.sourceHeight * 8)

    fun prepareOverview(image: DevelopedRaw) {
        val key = RawCacheKey(image.sourceStamp, image.lensCaRequested)
        if (maxOf(image.width, image.height) <= 2048 || key in overviews) return
        val frame = image.withFrame { nativeImages.raw_overview(it) } ?: return
        val reduced = DevelopedRaw(frame, key.stamp, key.lensCa, PixelSize(image.width, image.height))
        overviews.remember(key, reduced)
        reduced.dispose()
    }

    fun preload(stamp: ImageSourceStamp, request: RawRequest, generation: Long, target: RawPreload) {
        val key = RawCacheKey(stamp, target.lensCa)
        if (key in overviews && (target.rank != 1 || key in rawMemory)) return
        val image = develop(stamp, request, generation, target.lensCa, ahead = target)
        try {
            prepareOverview(image)
        } finally {
            image.dispose()
        }
    }

    fun develop(stamp: ImageSourceStamp, request: RawRequest, generation: Long, lensCa: Boolean, ahead: RawPreload? = null): DevelopedRaw {
        val key = RawCacheKey(stamp, lensCa)
        rawMemory.acquire(key)?.let {
            if (trace) System.err.println("RAW preview memory cache hit")
            if (ahead == null && it.pending.compareAndSet(true, false)) storeRaw(key, it.image)
            return it.image
        }
        val file = rawPath(stamp, lensCa)
        val cached = read(file) { path ->
            nativeImages.raw_read_cached(path, stamp.source.toString())?.let { frame -> DevelopedRaw(frame, stamp, lensCa) }
        }
        if (cached != null) {
            rawMemory.remember(key, CachedRaw(cached, false), ahead?.rank ?: 0)
            if (trace) System.err.println("RAW preview disk cache hit")
            return cached
        }
        val decoded = request.load(stamp, generation, lensCa)
        if (stillCurrent(stamp)) {
            rawMemory.remember(key, CachedRaw(decoded, ahead != null), ahead?.rank ?: 0)
            if (ahead == null) storeRaw(key, decoded)
        }
        return decoded
    }

    private fun storeRaw(key: RawCacheKey, image: DevelopedRaw) {
        if (image.retain()) write("raw", key.stamp, image::dispose) {
            val file = rawPath(key.stamp, key.lensCa)
            image.withFrame { frame -> nativeImages.raw_write_cached(file.toString(), frame) } == 0
        }
    }

    fun rawDimensions(stamp: ImageSourceStamp): PixelSize? {
        val file = sequenceOf(rawPath(stamp, false), rawPath(stamp, true))
            .firstOrNull { Files.isRegularFile(it) } ?: return null
        val size = IntArray(2)
        return if (nativeImages.raw_cached_dimensions(file.toString(), size) == 0) PixelSize(size[0], size[1]) else null
    }

    // BM3D memory entries are inserted, used and released on the editor event thread.
    fun bm3d(key: Bm3dCacheKey): DenoisedPreview? = bm3dMemory[key]

    fun readBm3d(key: Bm3dCacheKey): DenoisedPreview? {
        val result = read(bm3dPath(key)) { path ->
            val fallback = IntArray(1)
            nativeImages.bm3d_read_cached(path, fallback)?.let { DenoisedPreview(it, fallback[0] != 0) }
        }
        if (result != null && trace) System.err.println("${key.settings.method.label} ${key.settings.strength}% disk cache hit")
        return result
    }

    fun rememberBm3d(key: Bm3dCacheKey, result: DenoisedPreview, persist: Boolean) {
        bm3dMemory.remember(key, result)
        if (!persist || !result.retain()) return
        val file = bm3dPath(key)
        write("bm3d", key.source, result::release) {
            result.withFrame { nativeImages.bm3d_write_cached(file.toString(), it, if (result.cpuFallback) 1 else 0) } == 0
        }
    }

    private fun rawPath(stamp: ImageSourceStamp, lensCa: Boolean): Path =
        cachePath("raw", stamp.toString() + RAW_DEVELOPMENT_CACHE_SUFFIX + if (lensCa) LENSFUN_RAW_CACHE_SUFFIX else "")

    private fun bm3dPath(key: Bm3dCacheKey): Path {
        val method = if (key.settings.method == DenoiseMethod.Nind) "\nNIND-v7" else ""
        val lensCa = if (key.lensCa) LENSFUN_RAW_CACHE_SUFFIX else ""
        val rawVersion = if (photoFormat(key.source.source) == PhotoFormat.Raw) RAW_DEVELOPMENT_CACHE_SUFFIX else ""
        return cachePath("bm3d", "${key.source}\n${key.settings.strength.toRawBits()}\n${key.mode.name}$method$lensCa$rawVersion")
    }

    private fun cachePath(kind: String, identity: String): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return directory.resolve("$kind-${HexFormat.of().formatHex(hash)}.f16")
    }

    private fun <T : Any> read(file: Path, load: (String) -> T?): T? {
        if (!Files.isRegularFile(file)) return null
        val result = load(file.toString())
        if (result == null) {
            if (trace) System.err.println("Preview cache miss: ${nativeImages.image_error()}")
        } else {
            runCatching { Files.setLastModifiedTime(file, FileTime.from(Instant.now())) }
        }
        return result
    }

    private fun write(kind: String, stamp: ImageSourceStamp, release: () -> Unit, save: () -> Boolean) {
        val task = CacheWrite(kind, release) saveCurrent@{
            if (!stillCurrent(stamp)) return@saveCurrent
            if (save()) {
                prune(kind)
                if (trace) System.err.println("$kind preview disk cache stored")
            } else if (trace) {
                System.err.println("Could not store preview cache entry: ${nativeImages.image_error()}")
            }
        }
        try {
            writer.execute(task)
        } catch (_: RejectedExecutionException) {
            val first = writer.queue.filterIsInstance<CacheWrite>().let { pending ->
                pending.firstOrNull { it.kind == "raw" } ?: pending.firstOrNull().takeIf { kind == "bm3d" }
            }
            if (first != null && writer.queue.remove(first)) first.release()
            try {
                writer.execute(task)
            } catch (_: RejectedExecutionException) {
                task.release()
            }
        }
    }

    private fun prune(kind: String) {
        val expired = FileTime.from(Instant.now().minus(1, ChronoUnit.DAYS))
        val entries = Files.list(directory).use { paths ->
            paths.map { path ->
                val name = path.fileName.toString()
                if (name.startsWith("$kind-") && name.endsWith(".f16")) {
                    runCatching { Triple(path, Files.getLastModifiedTime(path), Files.size(path)) }.getOrNull()
                } else {
                    if (name.startsWith("preview-") && name.endsWith(".partial")) runCatching {
                        if (Files.getLastModifiedTime(path) < expired) Files.deleteIfExists(path)
                    }
                    null
                }
            }.toList().filterNotNull().sortedByDescending { it.second }
        }
        var bytes = 0L
        for ((path, _, size) in entries) {
            bytes += size
            if (bytes > 1024 * mib) runCatching { Files.deleteIfExists(path) }
        }
    }

    override fun close() {
        rawMemory.close()
        overviews.close()
        bm3dMemory.close()
        writer.shutdown()
    }

    private class CacheWrite(val kind: String, val release: () -> Unit, val save: () -> Unit) : Runnable {
        override fun run() {
            try {
                runCatching(save).onFailure { System.err.println("Could not write preview cache: ${it.message}") }
            } finally {
                release()
            }
        }
    }

    companion object {
        private const val mib = 1024L * 1024
        fun stillCurrent(stamp: ImageSourceStamp): Boolean =
            runCatching { ImageSourceStamp.read(stamp.source) == stamp }.getOrDefault(false)
    }
}

internal class RawReadAhead(private val scope: CoroutineScope, private val frames: PreviewFrameCache) : AutoCloseable {
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val request = RawRequest()
    private var sequence = 0L
    private var active: RawPreload? = null
    private var job: Job? = null
    private var queue = emptyList<RawPreload>()

    fun select(path: Path?, neighbours: List<RawPreload> = emptyList()) {
        queue = emptyList()
        if (path != null && active?.path == path) {
            active?.rank = 1
        } else if (active !in neighbours) {
            request.update(++sequence)
            job?.cancel()
            job = null
            active = null
        }
    }

    fun loading(path: Path): Pair<Boolean, Job>? {
        val target = active?.takeIf { it.path == path } ?: return null
        return job?.let { target.lensCa to it }
    }

    fun schedule(targets: List<RawPreload>, current: DevelopedRaw?) {
        if (current != null) scope.launch(worker) { frames.prepareOverview(current) }
        queue = targets.filterIndexed { index, target ->
            val running = active?.takeIf { it == target }
            (running ?: target).rank = index + 1
            running == null
        }
        if (job == null) next()
    }

    private fun next() {
        val target = queue.firstOrNull() ?: return
        queue = queue.drop(1)
        active = target
        val token = ++sequence
        request.update(token)
        job = scope.launch(worker) {
            runCatching {
                val stamp = ImageSourceStamp.read(target.path)
                ensureActive()
                frames.preload(stamp, request, token, target)
            }
            ensureActive()
            EventQueue.invokeLater {
                if (sequence == token) {
                    active = null
                    job = null
                    next()
                }
            }
        }
    }

    override fun close() = request.close()
}

private class FrameMemory<K, V : Any>(
    private var limit: Long, private val size: (V) -> Long,
    private val retain: (V) -> Boolean, private val release: (V) -> Unit,
    private val maximumEntries: Int = 8,
) {
    private val entries = LinkedHashMap<K, V>(8, 0.75f, true)
    private var bytes = 0L
    private var closed = false
    var usage by mutableStateOf(FrameUsage(0, 0))
        private set

    @Synchronized fun resize(bytes: Long) {
        limit = bytes
        trim()
    }

    @Synchronized operator fun get(key: K): V? = entries[key]
    @Synchronized operator fun contains(key: K): Boolean = entries.containsKey(key)
    @Synchronized fun anyKey(matches: (K) -> Boolean) = entries.keys.any(matches)
    @Synchronized fun fits(size: Long) = size <= limit

    @Synchronized fun acquire(key: K): V? = entries[key]?.takeIf(retain)

    @Synchronized fun remember(key: K, frame: V, ahead: Int = 0) {
        val weight = size(frame)
        val slots = if (ahead > 1) ahead + 1 else 1
        if (closed || weight * slots > limit || !retain(frame)) return
        entries.put(key, frame)?.let {
            bytes -= size(it)
            release(it)
        }
        bytes += weight
        trim()
    }

    private fun trim() {
        val oldest = entries.values.iterator()
        while (bytes > limit || entries.size > maximumEntries) {
            val removed = oldest.next()
            oldest.remove()
            bytes -= size(removed)
            release(removed)
        }
        usage = FrameUsage(bytes, entries.size)
    }

    @Synchronized fun close() {
        closed = true
        entries.values.forEach(release)
        entries.clear()
        bytes = 0
        usage = FrameUsage(0, 0)
    }
}

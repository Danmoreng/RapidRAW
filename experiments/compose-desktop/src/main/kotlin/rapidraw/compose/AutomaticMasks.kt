package rapidraw.compose

import com.sun.jna.Pointer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal class AutomaticMasks(private val processing: ProcessingPreferences) : AutoCloseable {
    private val manifestText by lazy { nativeImages.segmentation_manifest() }
    private val manifest by lazy { Json.parseToJsonElement(manifestText).jsonObject }
    private val preferences = composeConfigDirectory.resolve("segmentation-model.properties")
    private var handle: Pointer? = null
    private var directory: Path? = null
    private var activePreference: InferenceProvider? = null

    val runtimeReady: Boolean get() = onnxRuntimePath() != null
    val modelMegabytes: Long get() = manifest.getValue("files").jsonArray
        .sumOf { it.jsonObject.getValue("bytes").jsonPrimitive.long }.let { (it + 999_999) / 1_000_000 }

    fun configuredDirectory(): Path? {
        val configured = System.getenv("RAPIDRAW_SEGMENTATION_MODELS")?.takeIf(String::isNotBlank)?.let(Path::of)
        val preferred = if (Files.isRegularFile(preferences)) runCatching {
            val property = Properties().apply { Files.newInputStream(preferences).use(::load) }
            property.getProperty("directory")?.let(Path::of)
        }.getOrNull() else null
        val revision = manifest.getValue("revision").jsonPrimitive.content.take(12)
        val fallback = composeConfigDirectory.resolve("models/segmentation-$revision")
        return listOfNotNull(configured, preferred, fallback).distinct().firstOrNull { root ->
            manifest.getValue("files").jsonArray.all { value ->
                val spec = value.jsonObject
                val file = root.resolve(spec.getValue("path").jsonPrimitive.content)
                runCatching { Files.isRegularFile(file) && Files.size(file) == spec.getValue("bytes").jsonPrimitive.long }
                    .getOrDefault(false)
            }
        }
    }

    suspend fun download(progress: (ModelDownloadProgress) -> Unit): Path {
        val folder = downloadPinnedModel("segmentation", manifestText, nativeImages::segmentation_verify, progress)
        writeProperties(preferences, Properties().apply { setProperty("directory", folder.toString()) }, "RapidRAW mask models")
        return folder
    }

    @Synchronized
    fun prepareSubject(models: Path, path: Path, image: PreviewImage) {
        val model = open(models)
        val stamp = if (image is DevelopedRaw) image.sourceStamp else ImageSourceStamp.read(path)
        fun prepare(frame: Pointer?): Int = nativeImages.segmentation_prepare_subject(model, path.toString(), stamp.toString(), frame)
        val result = if (image is DevelopedRaw) image.withFrame(::prepare) ?: error("The selected photo changed.") else prepare(null)
        checkNative(result, "Could not prepare subject selection.")
    }

    @Synchronized
    fun select(models: Path, path: Path, image: PreviewImage, method: MaskKind, points: FloatArray): AutomaticMaskResult {
        val model = open(models)
        val stamp = if (image is DevelopedRaw) image.sourceStamp else ImageSourceStamp.read(path)
        val code = if (method == MaskKind.Subject) 0 else 1
        fun infer(frame: Pointer?) = nativeReply {
            nativeImages.segmentation_run(model, path.toString(), stamp.toString(), frame, code, points, it)
        }.jsonObject
        val result = if (image is DevelopedRaw) {
            image.withFrame(::infer) ?: error("The selected photo changed.")
        } else {
            infer(null)
        }
        val status = result.getValue("provider").jsonObject
        val provider = checkNotNull(InferenceProvider.fromWire(status.getValue("active").jsonPrimitive.content))
        return AutomaticMaskResult(MaskShape.Automatic(method, result.getValue("bitmap").jsonPrimitive.content), provider,
            status["fallback"]?.jsonPrimitive?.contentOrNull)
    }

    private fun open(models: Path): Pointer {
        val webGpuLibrary = onnxWebGpuPath()
        val requested = processing.inference(webGpuLibrary)
        if (directory == models && activePreference == requested) handle?.let { return it }
        close()
        val runtime = onnxRuntimePath() ?: error("The ONNX Runtime library for automatic masks is missing.")
        val options = buildJsonObject {
            put("requested", requested.wireName)
            webGpuLibrary?.let { put("webgpu_library", it.toString()) }
        }
        val model = nativeImages.segmentation_open(models.toString(), runtime.toString(), options.toString())
            ?: error(nativeImages.image_error()?.takeIf(String::isNotBlank) ?: "Could not open automatic mask models.")
        handle = model
        directory = models
        activePreference = requested
        return model
    }

    @Synchronized
    fun releaseSessions() {
        handle?.let(nativeImages::segmentation_release_sessions)
    }

    @Synchronized
    override fun close() {
        handle?.let(nativeImages::segmentation_close)
        handle = null
        directory = null
        activePreference = null
    }
}

internal data class AutomaticMaskResult(val shape: MaskShape.Automatic, val provider: InferenceProvider, val fallback: String?)

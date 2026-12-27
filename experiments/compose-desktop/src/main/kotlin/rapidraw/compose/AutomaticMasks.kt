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

internal enum class PhotoModel(val folder: String, val environment: String, val label: String, val code: Int?) {
    Mask("segmentation", "RAPIDRAW_SEGMENTATION_MODELS", "Subject and foreground", null),
    Sky("sky", "RAPIDRAW_SKY_MODELS", "Sky", 0),
    Nind("nind", "RAPIDRAW_NIND_MODELS", "NIND", 1),
    Faces("faces", "RAPIDRAW_FACE_MODELS", "Faces and eyes for series review", 2),
    People("people", "RAPIDRAW_PEOPLE_MODELS", "Local people search", 3),
}

internal class PhotoModelAssets(private val model: PhotoModel) {
    private val manifestText by lazy {
        model.code?.let(nativeImages::photo_model_manifest) ?: nativeImages.segmentation_manifest()
    }
    private val manifest by lazy { Json.parseToJsonElement(manifestText).jsonObject }
    private val preferences = composeConfigDirectory.resolve("${model.folder}-model.properties")
    val modelMegabytes: Long get() = manifest.getValue("files").jsonArray
        .sumOf { it.jsonObject.getValue("bytes").jsonPrimitive.long }.let { (it + 999_999) / 1_000_000 }

    fun configuredDirectory(): Path? {
        val configured = System.getenv(model.environment)?.takeIf(String::isNotBlank)?.let(Path::of)
        val preferred = if (Files.isRegularFile(preferences)) runCatching {
            val property = Properties().apply { Files.newInputStream(preferences).use(::load) }
            property.getProperty("directory")?.let(Path::of)
        }.getOrNull() else null
        val revision = manifest.getValue("revision").jsonPrimitive.content.take(12)
        val relative = "models/${model.folder}-$revision"
        val fallback = composeConfigDirectory.resolve(relative)
        val bundled = System.getProperty("compose.application.resources.dir")?.let { Path.of(it).resolve(relative) }
        return listOfNotNull(configured, preferred, fallback, bundled).distinct().firstOrNull { root ->
            manifest.getValue("files").jsonArray.all { value ->
                val spec = value.jsonObject
                val file = root.resolve(spec.getValue("path").jsonPrimitive.content)
                runCatching { Files.isRegularFile(file) && Files.size(file) == spec.getValue("bytes").jsonPrimitive.long }
                    .getOrDefault(false)
            }
        }
    }

    suspend fun download(progress: (ModelDownloadProgress) -> Unit): Path {
        val shared = when (model) {
            PhotoModel.Sky -> PhotoModel.Faces
            PhotoModel.Faces -> PhotoModel.Sky
            else -> null
        }?.let { PhotoModelAssets(it).configuredDirectory() }
        val folder = downloadPinnedModel(model.folder, manifestText, { directory ->
            model.code?.let { nativeImages.photo_model_verify(it, directory) } ?: nativeImages.segmentation_verify(directory)
        }, progress, shared)
        writeProperties(preferences, Properties().apply { setProperty("directory", folder.toString()) }, "RapidRAW ${model.label} models")
        return folder
    }
}

internal class AutomaticMasks(private val processing: ProcessingPreferences) : AutoCloseable {
    private var handle: Pointer? = null
    private var directory: Path? = null
    private var activePreference: InferenceProvider? = null
    private var activeSky = false

    @Synchronized
    fun prepareSubject(models: Path, path: Path, image: PreviewImage) {
        val model = open(models, sky = false)
        val stamp = if (image is DevelopedRaw) image.sourceStamp else ImageSourceStamp.read(path)
        fun prepare(frame: Pointer?): Int = nativeImages.segmentation_prepare_subject(model, path.toString(), stamp.toString(), frame)
        val result = if (image is DevelopedRaw) image.withFrame(::prepare) ?: error("The selected photo changed.") else prepare(null)
        checkNative(result, "Could not prepare subject selection.")
    }

    @Synchronized
    fun select(models: Path, path: Path, image: PreviewImage, method: MaskKind, points: FloatArray): AutomaticMaskResult {
        val model = open(models, sky = method == MaskKind.Sky)
        val stamp = if (image is DevelopedRaw) image.sourceStamp else ImageSourceStamp.read(path)
        val code = when (method) {
            MaskKind.Subject -> 0
            MaskKind.Foreground -> 1
            MaskKind.Sky -> 2
            else -> error("Choose an automatic mask.")
        }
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

    private fun open(models: Path, sky: Boolean): Pointer {
        val webGpuLibrary = onnxWebGpuPath()
        val requested = processing.inference(webGpuLibrary)
        if (directory == models && activePreference == requested && activeSky == sky) handle?.let { return it }
        close()
        val runtime = onnxRuntimePath() ?: error("The ONNX Runtime library for automatic masks is missing.")
        val options = buildJsonObject {
            put("requested", requested.wireName)
            webGpuLibrary?.let { put("webgpu_library", it.toString()) }
        }
        val open = if (sky) nativeImages::segmentation_open_sky else nativeImages::segmentation_open
        val model = open(models.toString(), runtime.toString(), options.toString())
            ?: error(nativeImages.image_error()?.takeIf(String::isNotBlank) ?: "Could not open automatic mask models.")
        handle = model
        directory = models
        activePreference = requested
        activeSky = sky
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

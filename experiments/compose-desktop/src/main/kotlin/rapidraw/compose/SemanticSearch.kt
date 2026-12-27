package rapidraw.compose

import com.sun.jna.Pointer
import com.sun.jna.Platform
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal data class EmbeddingStatus(val indexed: Int, val pending: Int, val failed: Int, val unavailable: Int, val failure: String?) {
    val total: Int get() = indexed + pending + failed + unavailable
}

internal data class EmbeddingStep(val advanced: Boolean, val busy: Boolean, val status: EmbeddingStatus)

internal enum class InferenceProvider(val wireName: String, val label: String) {
    Auto("auto", "Auto"), Cpu("cpu", "CPU"), WebGpu("web_gpu", "WebGPU"), DirectMl("direct_ml", "DirectML"), Cuda("cuda", "CUDA");

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wireName == value }
    }
}

internal data class ProviderStatus(
    val requested: InferenceProvider, val active: InferenceProvider, val device: String?, val fallback: String?,
    val precision: EmbeddingPrecision? = null,
)

internal enum class EmbeddingPrecision(val label: String, val downloadSize: String, val property: String) {
    Fp32("FP32", "1.8 GB", "directory"),
    Fp16("FP16", "910 MB", "directory.fp16"),
}

internal data class SemanticConfiguration(
    val directory: Path?, val runtimeReady: Boolean, val download: EmbeddingPrecision?,
)

internal data class CatalogFilters(
    val folder: Path?, val rating: Int, val flags: FlagFilter, val label: PhotoColorLabel?, val capture: CaptureMetadata,
    val album: Long? = null,
    val people: Set<Long> = emptySet(), val confirmedOnly: Boolean = false,
) {
    fun wire() = buildJsonObject {
        folder?.let { put("folder", it.toString()) }
        album?.let { put("album", it) }
        if (people.isNotEmpty()) {
            put("people", JsonArray(people.map(::JsonPrimitive)))
            put("confirmed_only", confirmedOnly)
        }
        put("minimum_rating", rating)
        when (flags) {
            FlagFilter.Picks -> put("flag", PhotoFlag.Pick.ordinal)
            FlagFilter.Rejected -> put("flag", PhotoFlag.Reject.ordinal)
            FlagFilter.HideRejected -> put("hide_rejected", true)
            FlagFilter.All -> Unit
        }
        label?.let { put("color_label", it.ordinal) }
        capture.writeTo(this)
    }
}

internal class SemanticSearch(private val catalogue: Catalog, private val processing: ProcessingPreferences) : AutoCloseable {
    fun captureChoices(): CaptureChoices = catalogue.captureChoices()

    fun backfillCapture(after: Long): Long? = catalogue.backfillCapture(after)

    private val preferences = composeConfigDirectory.resolve("embedding-model.properties")
    private var model: Pointer? = null
    private var activeSelection: ModelSelection? = null

    val runtime: Path? get() = onnxRuntimePath()

    private val webGpuLibrary: Path? by lazy(::onnxWebGpuPath)
    private val gpuPrecision: EmbeddingPrecision by lazy {
        val requested = preferredGpuProvider()
        val prefersFp16 = runtime?.let {
            nativeImages.semantic_prefers_fp16(it.toString(), providerOptions(requested).toString()) != 0
        } == true
        if (prefersFp16) EmbeddingPrecision.Fp16 else EmbeddingPrecision.Fp32
    }

    private data class ModelSelection(
        val fp32: Path?, val fp16: Path?, val requested: InferenceProvider, val preferred: EmbeddingPrecision,
    ) {
        val directory: Path? get() = fp16?.takeIf { preferred == EmbeddingPrecision.Fp16 } ?: fp32 ?: fp16
        val needsDownload: Boolean get() = when (preferred) {
            EmbeddingPrecision.Fp32 -> fp32 == null
            EmbeddingPrecision.Fp16 -> fp16 == null
        }
    }

    fun configuration(): SemanticConfiguration {
        val selection = selection()
        return SemanticConfiguration(selection.directory, runtime != null, selection.preferred.takeIf { selection.needsDownload })
    }

    @Synchronized
    fun providerStatus(): ProviderStatus? {
        val pointer = model ?: return null
        if (activeSelection?.requested != providerPreference()) return null
        val json = nativeReply { nativeImages.semantic_model_status(pointer, it) }.jsonObject
        return ProviderStatus(
            checkNotNull(InferenceProvider.fromWire(json.optionalText("requested"))),
            checkNotNull(InferenceProvider.fromWire(json.optionalText("active"))),
            json.optionalText("device"), json.optionalText("fallback"),
            EmbeddingPrecision.entries.firstOrNull { it.name.equals(json.optionalText("precision"), ignoreCase = true) },
        )
    }

    private fun modelProperties() = Properties().apply {
        if (Files.isRegularFile(preferences)) Files.newInputStream(preferences).use(::load)
    }

    private fun selection(): ModelSelection {
        val properties = modelProperties()
        fun directory(precision: EmbeddingPrecision, variable: String) =
            environmentPath(variable)
                ?: properties.getProperty(precision.property)?.let { Path.of(it).toAbsolutePath().normalize() }
        val requested = providerPreference()
        return ModelSelection(
            directory(EmbeddingPrecision.Fp32, "RAPIDRAW_EMBEDDING_MODEL"),
            directory(EmbeddingPrecision.Fp16, "RAPIDRAW_EMBEDDING_MODEL_FP16"),
            requested, if (requested == InferenceProvider.Cpu) EmbeddingPrecision.Fp32 else gpuPrecision,
        )
    }

    private fun providerPreference(): InferenceProvider =
        if (processing.mode == ProcessingMode.CpuOnly) InferenceProvider.Cpu else preferredGpuProvider()

    private fun preferredGpuProvider(): InferenceProvider =
        if (Platform.isWindows() &&
            System.getenv("RAPIDRAW_EMBEDDING_CUDA") == "1" &&
            runtime?.resolveSibling("onnxruntime_providers_cuda.dll")?.let(Files::isRegularFile) == true)
            InferenceProvider.Cuda else InferenceProvider.Auto

    @Synchronized
    fun selectDirectory(directory: Path, precision: EmbeddingPrecision? = null) {
        val detected = precision ?: if (Files.isRegularFile(directory.resolve("onnx/model_fp16.onnx")))
            EmbeddingPrecision.Fp16 else EmbeddingPrecision.Fp32
        val result = when (detected) {
            EmbeddingPrecision.Fp32 -> nativeImages.semantic_verify_assets(directory.toString())
            EmbeddingPrecision.Fp16 -> nativeImages.semantic_verify_fp16_assets(directory.toString())
        }
        checkNative(result, "Could not verify the EmbeddingGemma 2 files.")
        saveModelProperties(modelProperties().apply {
            setProperty(detected.property, directory.toAbsolutePath().normalize().toString())
        })
        close()
    }

    @Synchronized
    fun clearDirectory() {
        val selection = selection()
        val precision = if (selection.fp16 != null &&
            (selection.preferred == EmbeddingPrecision.Fp16 || selection.fp32 == null))
            EmbeddingPrecision.Fp16 else EmbeddingPrecision.Fp32
        saveModelProperties(modelProperties().apply { remove(precision.property) })
        close()
    }

    private fun saveModelProperties(properties: Properties) =
        writeProperties(preferences, properties, "RapidRAW embedding model")

    private fun providerOptions(requested: InferenceProvider) = buildJsonObject {
        put("requested", requested.wireName)
        webGpuLibrary?.let { put("webgpu_library", it.toString()) }
        environmentPath("RAPIDRAW_INFERENCE_PROFILE_DIR")?.let { put("profile_directory", it.toString()) }
        System.getenv("RAPIDRAW_INFERENCE_DEVICE_ID")?.toUIntOrNull()?.let { put("device_id", it.toLong()) }
    }

    @Synchronized
    private fun model(selection: ModelSelection = selection()): Pointer {
        check(selection.directory != null) { "Choose the EmbeddingGemma 2 model files to use content search." }
        val runtime = runtime ?: error("The offline ONNX Runtime library is missing.")
        if (activeSelection == selection) model?.let { return it }
        close()
        val opened = nativeImages.semantic_model_open_v3(selection.fp32?.toString(), selection.fp16?.toString(),
            runtime.toString(), providerOptions(selection.requested).toString())
            ?: error(nativeImages.image_error() ?: "Could not open the EmbeddingGemma 2 model.")
        activeSelection = selection
        model = opened
        return opened
    }

    fun status(): EmbeddingStatus = readStatus(catalogue.semantic(null, "status").jsonObject)

    fun prepare(): EmbeddingStatus = readStatus(catalogue.semantic(null, "prepare").jsonObject)

    fun retry(): EmbeddingStatus = readStatus(catalogue.semantic(null, "retry_failures").jsonObject)

    @Synchronized
    fun indexOne(): EmbeddingStep {
        val step = catalogue.semantic(model(), "index_one").jsonObject
        return EmbeddingStep(step.flag("advanced"), step.flag("busy"), readStatus(step.getValue("status").jsonObject))
    }

    @Synchronized
    fun find(query: String, similar: PhotoId?, filters: CatalogFilters): List<Photo> {
        val result = catalogue.semantic(if (similar == null) model() else null, if (similar == null) "text" else "similar") {
            if (similar == null) put("query", query)
            else put("path", similar.source.toString())
            put("filter", filters.wire())
        }
        return result.jsonArray.mapNotNull { item ->
            val entry = item.jsonObject
            val root = Path.of(entry.getValue("folder").jsonPrimitive.content).toAbsolutePath().normalize()
            val path = root.resolve(entry.getValue("relative").jsonPrimitive.content).normalize()
            check(path.startsWith(root) && path != root) { "Invalid photo search result path." }
            val id = PhotoId(path, entry.number("copy"))
            val variant = entry.getValue("variant").jsonPrimitive.long
            val saved = runCatching { catalogue.load(id) }.getOrNull()?.takeIf { it.version?.variant == variant }
                ?: return@mapNotNull null
            val format = photoFormat(path) ?: return@mapNotNull null
            Photo(id, format, path.takeIf { format != PhotoFormat.Raw }, catalogVersion = saved.version).withSavedRecipe(saved)
        }
    }

    @Synchronized
    override fun close() {
        model?.let(nativeImages::semantic_model_close)
        model = null
        activeSelection = null
    }

    private fun readStatus(json: JsonObject): EmbeddingStatus = EmbeddingStatus(
        json.number("indexed"), json.number("pending"), json.number("failed"), json.number("unavailable"),
        json["failure"]?.jsonPrimitive?.contentOrNull,
    )
}

private fun environmentPath(key: String): Path? =
    System.getenv(key)?.takeIf(String::isNotBlank)?.let { Path.of(it).toAbsolutePath().normalize() }

internal fun onnxRuntimePath(): Path? {
    val name = if (Platform.isWindows()) "onnxruntime.dll" else "libonnxruntime.so"
    val bundled = System.getProperty("compose.application.resources.dir")?.let { Path.of(it, "native", name) }
    val managed = if (Platform.isWindows()) composeConfigDirectory.resolve("runtimes/onnx-cuda").takeIf {
        Files.isRegularFile(it.resolve("onnxruntime_providers_cuda.dll"))
    }?.resolve(name)?.takeIf(Files::isRegularFile) else null
    return (environmentPath("RAPIDRAW_ONNX_RUNTIME") ?: managed ?: bundled)?.takeIf(Files::isRegularFile)
}

internal fun onnxWebGpuPath(): Path? {
    val name = if (Platform.isWindows()) "onnxruntime_providers_webgpu.dll" else "libonnxruntime_providers_webgpu.so"
    return environmentPath("RAPIDRAW_ONNX_WEBGPU") ?: System.getProperty("compose.application.resources.dir")
        ?.let { Path.of(it, "native", name).takeIf(Files::isRegularFile) }
}

private fun JsonObject.optionalText(key: String) = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.int
private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean

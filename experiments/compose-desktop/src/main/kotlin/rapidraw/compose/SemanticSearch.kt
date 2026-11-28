package rapidraw.compose

import com.sun.jna.Pointer
import com.sun.jna.Platform
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlinx.serialization.json.JsonObject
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
    Auto("auto", "Auto"), Cpu("cpu", "CPU"), WebGpu("web_gpu", "WebGPU"), DirectMl("direct_ml", "DirectML");

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wireName == value }
    }
}

internal data class ProviderStatus(
    val requested: InferenceProvider, val active: InferenceProvider, val device: String?, val fallback: String?,
)

internal data class SemanticConfiguration(val directory: Path?, val runtimeReady: Boolean, val provider: InferenceProvider)

internal data class CatalogFilters(
    val folder: Path?, val rating: Int, val flags: FlagFilter, val label: PhotoColorLabel?, val capture: CaptureMetadata,
    val album: Long? = null,
) {
    fun wire() = buildJsonObject {
        folder?.let { put("folder", it.toString()) }
        album?.let { put("album", it) }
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

internal class SemanticSearch(private val catalogue: Catalog) : AutoCloseable {
    fun captureChoices(): CaptureChoices = catalogue.captureChoices()

    fun backfillCapture(after: Long): Long? = catalogue.backfillCapture(after)

    private val preferences = composeConfigDirectory.resolve("embedding-model.properties")
    private val providerPreferences = composeConfigDirectory.resolve("embedding-provider.properties")
    private var model: Pointer? = null
    private var activeDirectory: Path? = null

    val runtime: Path?
        get() {
            val name = if (Platform.isWindows()) "onnxruntime.dll" else "libonnxruntime.so"
            val configured = System.getenv("RAPIDRAW_ONNX_RUNTIME")?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it).toAbsolutePath().normalize() }
            val bundled = System.getProperty("compose.application.resources.dir")?.let { Path.of(it, "native", name) }
            return (configured ?: bundled)?.takeIf(Files::isRegularFile)
        }

    private val webGpuLibrary: Path? by lazy {
        val name = if (Platform.isWindows()) "onnxruntime_providers_webgpu.dll" else "libonnxruntime_providers_webgpu.so"
        environmentPath("RAPIDRAW_ONNX_WEBGPU") ?: System.getProperty("compose.application.resources.dir")?.let { resources ->
            Path.of(resources, "native", name).takeIf(Files::isRegularFile)
        }
    }

    val providers: List<InferenceProvider> by lazy {
        val gpu = if (Platform.isWindows() && webGpuLibrary == null) InferenceProvider.DirectMl else InferenceProvider.WebGpu
        listOf(InferenceProvider.Auto, InferenceProvider.Cpu, gpu)
    }

    private fun configuredProvider(): InferenceProvider {
        if (!Files.isRegularFile(providerPreferences)) return InferenceProvider.Auto
        val values = Properties().apply { Files.newInputStream(providerPreferences).use(::load) }
        return InferenceProvider.fromWire(values.getProperty("provider"))?.takeIf { it in providers } ?: InferenceProvider.Auto
    }

    fun configuration() = SemanticConfiguration(configuredDirectory(), runtime != null, configuredProvider())

    @Synchronized
    fun selectProvider(provider: InferenceProvider) {
        writeProperties(providerPreferences, Properties().apply {
            setProperty("provider", provider.wireName)
        }, "RapidRAW inference provider")
        close()
    }

    @Synchronized
    fun providerStatus(): ProviderStatus? {
        val pointer = model ?: return null
        val json = nativeReply { nativeImages.semantic_model_status(pointer, it) }.jsonObject
        return ProviderStatus(
            checkNotNull(InferenceProvider.fromWire(json.optionalText("requested"))),
            checkNotNull(InferenceProvider.fromWire(json.optionalText("active"))),
            json.optionalText("device"), json.optionalText("fallback"),
        )
    }

    fun configuredDirectory(): Path? {
        val given = System.getenv("RAPIDRAW_EMBEDDING_MODEL")?.takeIf { it.isNotBlank() }
        if (given != null) return Path.of(given).toAbsolutePath().normalize()
        if (!Files.isRegularFile(preferences)) return null
        val values = Properties().apply { Files.newInputStream(preferences).use(::load) }
        return values.getProperty("directory")?.let { Path.of(it).toAbsolutePath().normalize() }
    }

    @Synchronized
    fun selectDirectory(directory: Path) {
        checkNative(nativeImages.semantic_verify_assets(directory.toString()), "Could not verify the EmbeddingGemma 2 files.")
        writeProperties(preferences, Properties().apply {
            setProperty("directory", directory.toAbsolutePath().normalize().toString())
        }, "RapidRAW embedding model")
        close()
    }

    @Synchronized
    fun clearDirectory() {
        Files.deleteIfExists(preferences)
        close()
    }

    @Synchronized
    private fun model(): Pointer {
        val directory = configuredDirectory() ?: error("Choose the EmbeddingGemma 2 model files to use content search.")
        val runtime = runtime ?: error("The offline ONNX Runtime library is missing.")
        if (activeDirectory == directory) model?.let { return it }
        val options = buildJsonObject {
            put("requested", configuredProvider().wireName)
            webGpuLibrary?.let { put("webgpu_library", it.toString()) }
            environmentPath("RAPIDRAW_INFERENCE_PROFILE_DIR")?.let { put("profile_directory", it.toString()) }
            System.getenv("RAPIDRAW_INFERENCE_DEVICE_ID")?.toUIntOrNull()?.let { put("device_id", it.toLong()) }
        }
        val opened = nativeImages.semantic_model_open_v2(directory.toString(), runtime.toString(), options.toString())
            ?: error(nativeImages.image_error() ?: "Could not open the EmbeddingGemma 2 model.")
        close()
        activeDirectory = directory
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
        activeDirectory = null
    }

    private fun readStatus(json: JsonObject): EmbeddingStatus = EmbeddingStatus(
        json.number("indexed"), json.number("pending"), json.number("failed"), json.number("unavailable"),
        json["failure"]?.jsonPrimitive?.contentOrNull,
    )
}

private fun environmentPath(key: String): Path? =
    System.getenv(key)?.takeIf(String::isNotBlank)?.let { Path.of(it).toAbsolutePath().normalize() }

private fun JsonObject.optionalText(key: String) = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.int
private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean

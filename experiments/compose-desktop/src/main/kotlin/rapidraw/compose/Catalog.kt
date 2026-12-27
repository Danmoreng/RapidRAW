package rapidraw.compose

import com.sun.jna.ptr.PointerByReference
import com.sun.jna.Pointer
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal data class CatalogVersion(val variant: Long, val revision: Long) {
    fun wire() = buildJsonObject {
        put("variant", variant)
        put("revision", revision)
    }

    companion object {
        fun read(value: JsonObject) = CatalogVersion(
            value.getValue("variant").jsonPrimitive.long,
            value.getValue("revision").jsonPrimitive.long,
        )
    }
}

internal data class CatalogRoot(val id: String, val label: String, val phase: String, val path: Path?)

internal data class CatalogPlan(
    val photos: Int,
    val composeSidecars: Int,
    val rapidRawSidecars: Int,
    val xmpSidecars: Int,
    val warnings: List<String>,
)

internal data class CatalogImport(
    val root: String,
    val phase: String,
    val photos: Int,
    val completed: Int,
    val blocked: Int,
    val variants: Int,
    val archived: Int,
    val unsupported: Int,
    val warnings: List<String>,
    val errors: List<String>,
) {
    val ready: Boolean get() = phase == "ready"
}

internal data class CatalogFolder(val root: String, val photos: List<Photo>, val notice: String?)
internal data class CatalogueAlbum(val id: Long, val name: String, val photos: Int)
internal const val metadataPageSize = 64
internal data class MetadataPage(val photos: List<Photo>, val nextOffset: Int?)

internal class Catalog(private val directory: Path? = null) : AutoCloseable {
    private val pointer = lazy {
        val config = composeConfigDirectory
        val path = (directory ?: catalogDirectory).resolve("catalog.sqlite3")
        nativeImages.catalog_open(path.toString(), installationId(config))
            ?: error(nativeImages.image_error() ?: "Could not open the photo catalogue.")
    }

    private fun request(type: String, fields: JsonObjectBuilder.() -> Unit = {}) =
        nativeReply { output ->
            val input = buildJsonObject {
                put("type", type)
                fields()
            }
            nativeImages.catalog_request(pointer.value, input.toString(), output)
        }

    fun semantic(model: Pointer?, type: String, fields: JsonObjectBuilder.() -> Unit = {}) = nativeReply { output ->
        val input = buildJsonObject {
            put("type", type)
            fields()
        }
        nativeImages.catalog_semantic_request(pointer.value, model, input.toString(), output)
    }

    fun people(op: String, fields: JsonObjectBuilder.() -> Unit = {}) = request("people") {
        put("action", buildJsonObject {
            put("op", op)
            fields()
        })
    }

    fun roots(): List<CatalogRoot> = request("roots").jsonArray.map { entry ->
        val root = entry.jsonObject
        CatalogRoot(root.text("id"), root.text("label"), root.text("phase"),
            root.optionalText("path")?.let(Path::of))
    }

    fun albums(): List<CatalogueAlbum> = request("albums").jsonArray.map { entry ->
        entry.jsonObject.run { CatalogueAlbum(getValue("id").jsonPrimitive.long, text("name"), int("photos")) }
    }

    fun createAlbum(name: String) = request("create_album") { put("name", name) }.jsonPrimitive.long

    fun renameAlbum(id: Long, name: String) {
        request("rename_album") {
            put("album", id)
            put("name", name)
        }
    }

    fun deleteAlbum(id: Long) {
        request("delete_album") { put("album", id) }
    }

    fun changeAlbum(id: Long, variants: List<Long>, add: Boolean) {
        request("change_album") {
            put("album", id)
            put("variants", buildJsonArray { variants.forEach { add(JsonPrimitive(it)) } })
            put("add", add)
        }
    }

    fun photoDescription(variant: Long): Map<DescriptionField, String> =
        request("photo_description") { put("variant", variant) }.jsonObject.let { values ->
            DescriptionField.entries.mapNotNull { field -> values.optionalText(field.key)?.let { field to it } }.toMap()
        }

    fun updatePhotoDescription(variants: List<Long>, changes: Map<DescriptionField, String>): Int =
        request("update_photo_description") {
            put("variants", buildJsonArray { variants.forEach { add(JsonPrimitive(it)) } })
            put("fields", buildJsonObject { changes.forEach { (field, value) -> put(field.key, value) } })
        }.jsonPrimitive.int

    fun metadata(offset: Int, query: String, filters: CatalogFilters, variant: Long? = null): MetadataPage {
        val page = request("list_metadata") {
            put("offset", offset)
            put("limit", metadataPageSize)
            put("filter", buildJsonObject {
                filters.wire().forEach { (key, value) -> put(key, value) }
                put("query", query)
                variant?.let { put("variant", it) }
            })
        }.jsonObject
        val photos = page.getValue("items").jsonArray.map { entry ->
            val fields = entry.jsonObject
            val root = Path.of(fields.text("folder")).toAbsolutePath().normalize()
            val source = root.resolve(fields.text("relative")).normalize()
            require(source.startsWith(root) && source != root) { "Invalid photo search result path." }
            val format = checkNotNull(photoFormat(source)) { "Unsupported catalogue photo type." }
            val id = PhotoId(source, fields.int("copy"))
            val capture = CaptureMetadata.read(fields.getValue("exif").jsonObject)
            val saved = fields["recipe"]?.takeUnless { it == JsonNull }?.jsonObject?.let {
                SavedRecipe(recipe(it), fields.bool("saved"))
            }
            Photo(id, format, source.takeIf { format != PhotoFormat.Raw }, catalogVersion = fields.version(),
                available = fields.bool("available"), recipeError = fields.optionalText("error"), capture = capture)
                .withSavedRecipe(saved)
        }
        return MetadataPage(photos, page.optionalText("next_offset")?.toInt())
    }

    fun plan(path: Path): CatalogPlan {
        val result = request("plan_import") { put("path", path.toString()) }.jsonObject
        return CatalogPlan(result.int("photos"), result.int("compose_sidecars"), result.int("rapidraw_sidecars"),
            result.int("xmp_sidecars"), result.strings("warnings"))
    }

    fun begin(path: Path): CatalogImport =
        importStatus(request("begin_import") { put("path", path.toString()) }.jsonObject)

    fun importBatch(root: String): CatalogImport = importStatus(request("import_batch") {
        put("root", root)
        put("limit", 8)
    }.jsonObject)

    fun retry(root: String): CatalogImport =
        importStatus(request("retry_import") { put("root", root) }.jsonObject)

    fun activate(root: String): CatalogImport =
        importStatus(request("activate_root") { put("root", root) }.jsonObject)

    fun relink(root: String, path: Path): Int {
        val result = request("relink_root") {
            put("root", root)
            put("path", path.toString())
        }.jsonObject
        return result.int("matched")
    }

    fun backup(destination: Path): Int {
        val result = request("backup") {
            put("destination", destination.toString())
            put("lut_directory", Luts.directory.toString())
        }.jsonObject
        return result.int("luts")
    }

    fun load(id: PhotoId): SavedRecipe? {
        val result = request("load_recipe") { photo(id) }
        if (result == JsonNull) return null
        return result.jsonObject.run {
            SavedRecipe(recipe(getValue("recipe").jsonObject), bool("saved"), version())
        }
    }

    fun save(id: PhotoId, recipe: Recipe, expected: CatalogVersion?): CatalogVersion? {
        val result = request("save_recipe") {
            photo(id)
            expected?.let { put("expected", it.wire()) }
            put("recipe", recipe.wire())
        }
        return result.takeUnless { it == JsonNull }?.jsonObject?.let(CatalogVersion::read)
    }

    fun copy(id: PhotoId, recipe: Recipe, expected: CatalogVersion?): Pair<PhotoId, CatalogVersion>? {
        val result = request("create_copy") {
            put("path", id.source.toString())
            put("source_copy", id.copy)
            expected?.let { put("expected", it.wire()) }
            put("recipe", recipe.wire())
        }
        if (result == JsonNull) return null
        return result.jsonObject.run { id.copy(copy = int("copy")) to version() }
    }

    fun remove(id: PhotoId, expected: CatalogVersion?): Boolean = request("remove_copy") {
        photo(id)
        expected?.let { put("expected", it.wire()) }
    }.jsonPrimitive.boolean

    fun trash(path: Path, expected: CatalogVersion?): String? = request("trash_photo") {
        put("path", path.toString())
        expected?.let { put("expected", it.wire()) }
    }.jsonPrimitive.contentOrNull

    fun captureChoices(): CaptureChoices = request("exif_choices").jsonObject.run {
        fun numbers(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.double }
        CaptureChoices(strings("dates").asReversed(), strings("cameras"), strings("lenses"),
            numbers("apertures"), numbers("exposure_times"), numbers("iso_values"), numbers("focal_lengths"))
    }

    fun backfillCapture(after: Long): Long? = request("backfill_exif") { put("after", after) }
        .takeUnless { it == JsonNull }?.jsonPrimitive?.long

    suspend fun folder(path: Path, include: PhotoId? = null): CatalogFolder? {
        val reconciliation = request("reconcile_folder") { put("path", path.toString()) }
        if (reconciliation == JsonNull) return null
        val summary = reconciliation.jsonObject
        val matches = mutableListOf<Photo>()
        var offset: Int? = 0
        while (offset != null) {
            currentCoroutineContext().ensureActive()
            val page = request("list_folder") {
                put("path", path.toString())
                put("offset", checkNotNull(offset))
                put("limit", 128)
            }.jsonObject
            for (entry in page.getValue("items").jsonArray) {
                val fields = entry.jsonObject
                val name = fields.text("filename")
                val source = path.resolve(name)
                check(source.parent == path) { "Invalid photo name in the catalogue." }
                val format = checkNotNull(photoFormat(source)) { "Unsupported catalogue photo type." }
                val id = PhotoId(source, fields.int("copy"))
                val recipe = fields["recipe"]?.takeUnless { it == JsonNull }?.jsonObject?.let(::recipe)
                val capture = fields["exif"]?.jsonObject?.let(CaptureMetadata::read) ?: CaptureMetadata()
                matches += Photo(
                    id, format, if (format == PhotoFormat.Raw) null else source,
                    catalogVersion = fields.version(), available = fields.bool("available"),
                    recipeError = fields.optionalText("error"),
                    capture = capture,
                ).withSavedRecipe(recipe?.let { SavedRecipe(it, fields.bool("saved")) })
            }
            offset = page.optionalText("next_offset")?.toInt()
        }
        val conflicts = summary.getValue("sidecar_conflicts").jsonObject.int("count")
        val unavailable = summary.int("unavailable")
        val notice = listOfNotNull(
            if (conflicts == 1) "One external sidecar change is recorded in the catalogue."
            else if (conflicts > 1) "$conflicts external sidecar changes are recorded in the catalogue." else null,
            if (unavailable > 0) "$unavailable catalogue photo(s) are unavailable." else null,
            summary.strings("warnings").firstOrNull(),
        ).takeIf { it.isNotEmpty() }?.joinToString(" ")
        return CatalogFolder(summary.text("root"), pairPhotoCompanions(matches, include), notice)
    }

    override fun close() {
        if (pointer.isInitialized()) nativeImages.catalog_close(pointer.value)
    }

    companion object {
        fun restore(source: Path, destination: Path): Int = nativeReply { output ->
            nativeImages.catalog_restore_backup(source.toString(), destination.toString(), output)
        }.jsonObject.int("luts")
    }
}

internal fun nativeReply(call: (PointerByReference) -> Int): kotlinx.serialization.json.JsonElement {
    val output = PointerByReference()
    checkNative(call(output), "Could not complete the catalogue operation.")
    val pointer = checkNotNull(output.value)
    try {
        return Json.parseToJsonElement(pointer.getString(0, "UTF-8"))
    } finally {
        nativeImages.catalog_free_result(pointer)
    }
}

private fun installationId(directory: Path): String {
    Files.createDirectories(directory)
    val file = directory.resolve("installation-id")
    return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
        channel.lock().use {
            val size = channel.size()
            require(size <= 80) { "Invalid catalogue installation ID." }
            if (size == 0L) {
                val value = UUID.randomUUID().toString()
                val bytes = ByteBuffer.wrap(value.encodeToByteArray())
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
                value
            } else {
                val bytes = ByteBuffer.allocate(size.toInt())
                while (bytes.hasRemaining()) {
                    check(channel.read(bytes) >= 0) { "Could not read the catalogue installation ID." }
                }
                bytes.array().decodeToString()
            }
        }
    }
}

private fun importStatus(value: JsonObject): CatalogImport = CatalogImport(
    value.text("root"), value.text("phase"), value.int("photos"), value.int("completed"), value.int("blocked"),
    value.int("variants"), value.int("archived_sidecars"), value.int("unusable_recipes"), value.strings("warnings"),
    value.getValue("errors").jsonArray.map { entry ->
        entry.jsonObject.run { "${text("path")} — ${text("error")}" }
    },
)

private fun Recipe.wire(): JsonObject = buildJsonObject {
    put("values", buildJsonArray { edit.native().forEach { add(JsonPrimitive(it)) } })
    put("rating", rating)
    put("flag", flag.ordinal)
    put("color_label", organization.color.ordinal)
    put("tags", buildJsonArray { organization.tags.forEach { add(JsonPrimitive(it)) } })
    put("healing", healing.strokes)
    put("masks", masks.wireMasks())
}

private fun recipe(value: JsonObject): Recipe {
    val wire = value.getValue("values").jsonArray
    val edit = Edit.fromNative(FloatArray(wire.size) { wire[it].jsonPrimitive.float })
    val organization = PhotoOrganization(PhotoColorLabel.entries[value.int("color_label")], value.strings("tags"))
    return Recipe(edit, value.int("rating"), PhotoFlag.entries[value.int("flag")], organization,
        HealingRecipe(value.getValue("healing").jsonArray), readLocalMasks(value["masks"]))
}

private fun JsonObjectBuilder.photo(id: PhotoId) {
    put("path", id.source.toString())
    put("copy", id.copy)
}

private fun JsonObject.version() = CatalogVersion.read(getValue("version").jsonObject)
private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.optionalText(key: String) = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean
private fun JsonObject.strings(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }

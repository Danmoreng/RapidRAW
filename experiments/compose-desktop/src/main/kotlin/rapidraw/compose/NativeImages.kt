package rapidraw.compose

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

interface PreviewLibrary : Library {
    fun preview_create_v2(window: Pointer, clipWindow: Pointer, luts: Pointer): Pointer?
    fun preview_adapter_name(preview: Pointer): Pointer
    fun preview_frame_presented(preview: Pointer): Int
    fun preview_upload(preview: Pointer, width: Int, height: Int, rgba: ByteArray, length: Int): Int
    fun preview_upload_camera(preview: Pointer, width: Int, height: Int, rgba: ByteArray, length: Int): Int
    fun preview_upload_raw(preview: Pointer, raw: Pointer): Int
    fun preview_upload_cull_raw(preview: Pointer, index: Int, raw: Pointer): Int
    fun preview_upload_cull_raster(preview: Pointer, index: Int, width: Int, height: Int, rgba: ByteArray, length: Int): Int
    fun preview_clear_cull(preview: Pointer)
    fun preview_set_modal_dim(preview: Pointer, dim: Float)
    fun preview_apply_healing(preview: Pointer, cullIndex: Int, patch: Pointer?): Int
    fun preview_set_local_masks(preview: Pointer, cullIndex: Int, work: String, overlay: Int): Int
    fun preview_set_local_parameters(preview: Pointer, values: FloatArray, count: Long, overlay: Int): Int
    fun preview_set_local_parameters_v2(preview: Pointer, values: FloatArray, ranges: FloatArray, count: Long, overlay: Int): Int
    fun segmentation_manifest(): String
    fun segmentation_verify(directory: String): Int
    fun segmentation_open(directory: String, runtime: String, options: String): Pointer?
    fun segmentation_open_sky(directory: String, runtime: String, options: String): Pointer?
    fun photo_model_manifest(model: Int): String
    fun photo_model_verify(model: Int, directory: String): Int
    fun series_open(directory: String?, runtime: String?, options: String): Pointer?
    fun series_analyze(series: Pointer, path: String, raw: Pointer?, jpeg: PointerByReference, output: PointerByReference): Int
    fun series_close(series: Pointer)
    fun nind_configure(directory: String?, runtime: String?, options: String?): Int
    fun segmentation_prepare_subject(model: Pointer, path: String, key: String, frame: Pointer?): Int
    fun segmentation_run(model: Pointer, path: String, key: String, frame: Pointer?, method: Int, points: FloatArray,
        output: PointerByReference): Int
    fun segmentation_close(model: Pointer)
    fun segmentation_release_sessions(model: Pointer)
    fun local_mask_map_points(frame: Pointer?, width: Int, height: Int, edit: FloatArray, editLength: Long,
        points: FloatArray, count: Long): Int
    fun preview_draw_cull(preview: Pointer, extent: IntArray, count: Int, rectangles: IntArray, modes: IntArray,
        edits: FloatArray, editLength: Long, transforms: FloatArray, focused: Int): Int
    fun preview_draw_v4(preview: Pointer, width: Int, height: Int, surfaceWidth: Int, surfaceHeight: Int,
        edit: FloatArray, editLength: Long, view: FloatArray, mode: Int, flags: Int, compare: Int): Int
    fun preview_start_histogram_v3(preview: Pointer, edit: FloatArray, editLength: Long, mode: Int, compare: Int): Int
    fun preview_poll_histogram(preview: Pointer, counts: IntArray): Int
    fun preview_start_scope(preview: Pointer, edit: FloatArray, editLength: Long, mode: Int,
        compare: Int, kind: Int, mask: Int): Int
    fun preview_poll_scope(preview: Pointer, output: Pointer, length: Long, counters: DoubleArray): Int
    fun preview_destroy(preview: Pointer)
    fun windows_choose_folder(owner: Pointer, title: String, initial: String?, accept: String,
        output: PointerByReference): Int
    fun windows_choose_lut(owner: Pointer, initial: String?, output: PointerByReference): Int
    fun windows_save_photo(owner: Pointer, initial: String?, filename: String, extension: String,
        output: PointerByReference): Int
    fun windows_free_folder(path: Pointer)
    fun windows_confirm_discard(owner: Pointer): Int
    fun photo_fullscreen_enter(window: Pointer): Pointer?
    fun photo_fullscreen_exit(state: Pointer): Int
    fun image_error(): String?
    fun raw_cached_dimensions(path: String, output: IntArray): Int
    fun export_raster_dimensions(path: String, output: IntArray): Int
    fun export_output_dimensions(edit: FloatArray, editLength: Long, width: Int, height: Int, edge: Int,
        output: IntArray): Int
    fun catalog_open(path: String, installation: String): Pointer?
    fun catalog_close(catalog: Pointer)
    fun catalog_request(catalog: Pointer, request: String, output: PointerByReference): Int
    fun catalog_restore_backup(source: String, destination: String, output: PointerByReference): Int
    fun catalog_free_result(output: Pointer)
    fun catalog_semantic_request(catalog: Pointer, model: Pointer?, request: String, output: PointerByReference): Int
    fun semantic_model_manifest(): String
    fun semantic_model_fp16_manifest(): String
    fun semantic_verify_assets(directory: String): Int
    fun semantic_verify_fp16_assets(directory: String): Int
    fun semantic_prefers_fp16(runtime: String, options: String): Int
    fun semantic_model_open_v3(directory: String?, fp16Directory: String?, runtime: String, options: String): Pointer?
    fun semantic_model_open_v2(directory: String, runtime: String, options: String): Pointer?
    fun semantic_model_status(model: Pointer, output: PointerByReference): Int
    fun semantic_model_close(model: Pointer)
    fun raw_set_gpu_preference(enabled: Int)
    fun raw_request_create(): Pointer
    fun bm3d_request_create(): Pointer
    fun denoise_preview_v3(path: String, method: Int, strength: Float, previewLimit: Int, preferGpu: Int, request: Pointer, lensCa: Int): Pointer?
    fun bm3d_request_cancel(request: Pointer)
    fun bm3d_request_progress(request: Pointer): Int
    fun bm3d_request_cpu_fallback(request: Pointer): Int
    fun bm3d_request_destroy(request: Pointer)
    fun bm3d_preview(path: String, method: Int, strength: Float, previewLimit: Int, request: Pointer): Pointer?
    fun bm3d_read_cached(path: String, cpuFallback: IntArray): Pointer?
    fun bm3d_write_cached(path: String, frame: Pointer, cpuFallback: Int): Int
    fun bm3d_frame_bytes(frame: Pointer): Long
    fun bm3d_frame_release(frame: Pointer)
    fun preview_upload_bm3d(viewport: Pointer, frame: Pointer?): Int
    fun preview_texture_limit(viewport: Pointer): Int
    fun heal_prepare_bm3d(frame: Pointer, recipe: String): Pointer?
    fun raw_request_update(request: Pointer, generation: Long)
    fun raw_request_destroy(request: Pointer)
    fun raw_load_v2(path: String, request: Pointer, generation: Long, lensCa: Int): Pointer?
    fun raw_overview(frame: Pointer): Pointer?
    fun raw_read_cached(path: String, source: String): Pointer?
    fun raw_write_cached(path: String, frame: Pointer): Int
    fun raw_width(frame: Pointer): Int
    fun raw_height(frame: Pointer): Int
    fun raw_has_canon_profiles(frame: Pointer): Int
    fun raw_has_camera_match(frame: Pointer): Int
    fun raw_lens_name(frame: Pointer): String
    fun raw_lens_info(frame: Pointer, values: FloatArray): Int
    fun raw_lens_calibration_focal(frame: Pointer): Float
    fun raw_pick_white_balance(frame: Pointer, u: Float, v: Float, edit: FloatArray, editLength: Long, values: FloatArray): Int
    fun raw_straighten_angle_v3(frame: Pointer, turns: Int, lensFlags: Int, distortion: Float, guides: FloatArray, angle: FloatArray): Int
    fun raster_straighten_angle_v2(rgba: ByteArray, length: Long, width: Int, height: Int, turns: Int,
        guides: FloatArray, angle: FloatArray): Int
    fun guided_perspective_crop(guides: FloatArray, width: Int, height: Int, angle: Float, crop: FloatArray): Int
    fun raw_release(frame: Pointer)
    fun heal_plan_displayed(raw: Pointer?, rgba: ByteArray?, length: Long, extents: IntArray?,
        points: FloatArray, count: Long, radius: Float, edit: FloatArray, editLength: Long, result: PointerByReference): Int
    fun heal_load_photo(path: String, target: Pointer?, width: Int, height: Int, edit: FloatArray,
        editLength: Long, previewLimit: Int, preferGpu: Int, request: Pointer): Pointer?
    fun heal_copy_displayed(source: Pointer, name: String, points: FloatArray, count: Long, radius: Float,
        edit: FloatArray, editLength: Long, result: PointerByReference): Int
    fun heal_free_plan(plan: Pointer)
    fun heal_prepare_raw(raw: Pointer, recipe: String): Pointer?
    fun heal_prepare_raster_v2(rgba: ByteArray, length: Long, extents: IntArray, recipe: String): Pointer?
    fun heal_release_patch(patch: Pointer)
    fun sidecar_load_for_photo_v5(
        path: String, copy: Int, edit: FloatArray, editLength: Long, metadata: IntArray, tags: PointerByReference,
        healing: PointerByReference, hasSavedRecipe: IntByReference,
    ): Int
    fun sidecar_save_for_photo_v3(
        path: String, copy: Int, create: Int, edit: FloatArray, editLength: Long, rating: Int,
        flag: Int, colorLabel: Int, tags: ByteArray, healing: String,
    ): Int
    fun sidecar_free_tags(tags: Pointer)
    fun sidecar_free_healing(healing: Pointer)
    fun raw_thumbnail(path: String, pixels: ByteArray, length: Long, dimensions: IntArray): Int
    fun thumbnail_renderer_create_v2(luts: Pointer): Pointer?
    fun thumbnail_renderer_destroy(renderer: Pointer)
    fun thumbnail_renderer_render_v2(
        renderer: Pointer, path: String, sourceKey: String, frame: Pointer?,
        edit: FloatArray, editLength: Long, healing: String, pixels: ByteArray, pixelLength: Long, dimensions: IntArray,
    ): Int
    fun preset_load_v2(path: String, edit: FloatArray, editLength: Long, scope: IntArray): Int
    fun preset_save_v2(path: String, edit: FloatArray, editLength: Long, groups: Int, tools: Int): Int
    fun export_capture_time(source: String, timestamp: ByteArray): Int
    fun raw_photo_metadata_v2(source: String, timestamp: ByteArray, values: DoubleArray, camera: ByteArray): Int
    fun raw_photo_details_json(source: String): Pointer?
    fun raw_photo_details_free(value: Pointer)
    fun export_photo_configured_v7(path: String, output: String, edit: FloatArray, editLength: Long,
        settings: IntArray, healing: String, request: Pointer, luts: Pointer): Int
    fun lut_store_create(directory: String): Pointer?
    fun lut_import(store: Pointer, path: String, id: ShortArray): Int
    fun lut_prepare(store: Pointer, id: String): Int
    fun lut_name(store: Pointer, id: String, name: ByteArray): Int
}

internal val nativeImages: PreviewLibrary by lazy {
    val path = System.getProperty("rapidraw.preview.library")?.let(Path::of)
        ?: System.getProperty("compose.application.resources.dir")?.let { resources ->
            Path.of(resources, "native", System.mapLibraryName("rapidraw_compose_preview"))
        }
        ?: error("The native preview library location is missing.")
    check(Files.isRegularFile(path)) { "Native preview library is missing: $path" }
    Native.load(path.toAbsolutePath().toString(), PreviewLibrary::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
}

internal fun checkNative(status: Int, fallback: String) {
    check(status == 0) { nativeImages.image_error()?.takeIf { it.isNotBlank() } ?: fallback }
}

internal class RawRequest : AutoCloseable {
    private val request = nativeImages.raw_request_create()

    fun update(generation: Long) = nativeImages.raw_request_update(request, generation)

    fun load(sourceStamp: ImageSourceStamp, generation: Long, lensCa: Boolean): DevelopedRaw {
        val frame = nativeImages.raw_load_v2(sourceStamp.source.toString(), request, generation, if (lensCa) 1 else 0)
            ?: error(nativeImages.image_error()?.takeIf { it.isNotBlank() } ?: "Could not develop RAW.")
        return DevelopedRaw(frame, sourceStamp, lensCa)
    }

    override fun close() = nativeImages.raw_request_destroy(request)
}

internal class DevelopedRaw(
    private val frame: Pointer,
    val sourceStamp: ImageSourceStamp,
    val lensCaRequested: Boolean,
    original: PixelSize? = null,
) : PreviewImage {
    private val refs = AtomicInteger(1)
    override val width: Int = nativeImages.raw_width(frame)
    override val height: Int = nativeImages.raw_height(frame)
    val hasCanonProfiles: Boolean = nativeImages.raw_has_canon_profiles(frame) != 0
    val hasCameraMatch: Boolean = nativeImages.raw_has_camera_match(frame) != 0
    val lens: LensInfo = run {
        val values = FloatArray(3)
        val available = nativeImages.raw_lens_info(frame, values)
        LensInfo(
            nativeImages.raw_lens_name(frame), values[0].takeIf { it > 0f },
            (values[1]..values[2]).takeIf { it.start > 0f }, available,
            nativeImages.raw_lens_calibration_focal(frame).takeIf { it > 0f },
        )
    }
    override val sourceWidth = original?.width ?: width
    override val sourceHeight = original?.height ?: height
    override val mode = 3
    val bytes get() = width.toLong() * height * 8

    // Selection and disposal are both on the event thread. The native call samples
    // a small patch of this frame's retained CPU pixels.
    fun pickWhiteBalance(u: Float, v: Float, edit: Edit): Pair<Float, Float> {
        val values = FloatArray(2)
        checkNative(
            nativeImages.raw_pick_white_balance(frame, u, v, edit.native(), Edit.NATIVE_LENGTH.toLong(), values),
            "Could not sample the developed RAW.",
        )
        return values[0] to values[1]
    }

    // Render and cache requests can outlive selection. Hold a lease through native access.
    fun retain(): Boolean {
        while (true) {
            val current = refs.get()
            if (current == 0) return false
            if (refs.compareAndSet(current, current + 1)) return true
        }
    }

    fun <T> withFrame(use: (Pointer) -> T): T? {
        if (!retain()) return null
        try {
            return use(frame)
        } finally {
            dispose()
        }
    }

    fun upload(preview: Pointer, cullIndex: Int? = null): Boolean =
        withFrame { frame ->
            val status = if (cullIndex == null) nativeImages.preview_upload_raw(preview, frame)
                else nativeImages.preview_upload_cull_raw(preview, cullIndex, frame)
            checkNative(status, "Could not upload RAW preview.")
        } != null

    override fun dispose() {
        if (refs.decrementAndGet() == 0) nativeImages.raw_release(frame)
    }
}

internal data class LensInfo(
    val name: String,
    val focal: Float?,
    val range: ClosedFloatingPointRange<Float>?,
    val available: Int,
    val calibrationFocal: Float?,
) {
    val hasLensfunCa: Boolean
        get() = (available and LensCorrection.ChromaticAberration.bit) != 0
}

internal val Edit.usesLensCa: Boolean get() = (lensCorrections and LensCorrection.ChromaticAberration.bit) != 0
internal const val LENSFUN_RAW_CACHE_SUFFIX = "\nlensfun-source-v2"

internal enum class LensCorrection(val bit: Int, val label: String) {
    Distortion(1, "Distortion"),
    ChromaticAberration(2, "Chromatic aberration"),
    Vignetting(4, "Vignetting"),
}

internal fun straightenAngle(image: PreviewImage, turns: Int, edit: Edit, guides: List<PerspectiveGuide>): Float? {
    val angle = FloatArray(1)
    val wire = guides.guideWire()
    val status = when (image) {
        is DevelopedRaw -> image.withFrame {
            nativeImages.raw_straighten_angle_v3(it, turns, edit.lensCorrections, edit.lensDistortionAdjustment, wire, angle)
        }
            ?: return null
        is PreviewPixels -> nativeImages.raster_straighten_angle_v2(image.rgba, image.rgba.size.toLong(),
            image.width, image.height, turns, wire, angle)
        else -> return null
    }
    checkNative(status, "Could not analyze straight lines.")
    return angle[0].takeIf(Float::isFinite)
}

internal fun guidedPerspectiveCrop(guides: List<PerspectiveGuide>, width: Int, height: Int, angle: Float = 0f): Crop? {
    val crop = FloatArray(4)
    val result = nativeImages.guided_perspective_crop(guides.guideWire(), width, height, angle, crop)
    if (result == 0) return null
    checkNative(result - 1, "Could not solve the perspective guides.")
    return Crop(crop[0], crop[1], crop[2], crop[3])
}

internal data class SavedRecipe(val recipe: Recipe, val exists: Boolean, val version: CatalogVersion? = null)

internal fun loadSavedRecipe(photo: PhotoId): SavedRecipe {
    val edit = FloatArray(Edit.NATIVE_LENGTH)
    val metadata = IntArray(3)
    val tagBuffer = PointerByReference()
    val healingBuffer = PointerByReference()
    val hasSavedRecipe = IntByReference()
    checkNative(
        nativeImages.sidecar_load_for_photo_v5(
            photo.source.toString(), photo.copy, edit, edit.size.toLong(), metadata, tagBuffer, healingBuffer,
            hasSavedRecipe,
        ),
        "Could not read sidecar.",
    )
    val tagPointer = tagBuffer.value
    val healingPointer = healingBuffer.value
    try {
        val tags = tagPointer?.getString(0, "UTF-8")?.split('\n').orEmpty()
        val work = healingPointer?.getString(0, "UTF-8")?.let { Json.parseToJsonElement(it).jsonObject }
        val healing = work?.get("healing")?.jsonArray?.let(::HealingRecipe) ?: HealingRecipe.Empty
        val organization = PhotoOrganization(PhotoColorLabel.entries[metadata[2]], tags)
        val recipe = Recipe(Edit.fromNative(edit), metadata[0], PhotoFlag.entries[metadata[1]], organization, healing,
            readLocalMasks(work?.get("masks")))
        return SavedRecipe(recipe, hasSavedRecipe.value != 0)
    } finally {
        tagPointer?.let(nativeImages::sidecar_free_tags)
        healingPointer?.let(nativeImages::sidecar_free_healing)
    }
}

internal fun saveRecipe(photo: PhotoId, recipe: Recipe, create: Boolean = false) {
    checkNative(
        nativeImages.sidecar_save_for_photo_v3(
            photo.source.toString(), photo.copy, if (create) 1 else 0, recipe.edit.native(),
            Edit.NATIVE_LENGTH.toLong(), recipe.rating, recipe.flag.ordinal, recipe.organization.color.ordinal,
            recipe.organization.tags.joinToString("\n", postfix = "\u0000").encodeToByteArray(),
            localWork(recipe.healing, recipe.masks),
        ),
        "Could not save sidecar.",
    )
}

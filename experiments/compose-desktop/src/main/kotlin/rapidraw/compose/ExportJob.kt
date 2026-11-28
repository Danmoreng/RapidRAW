package rapidraw.compose

import java.nio.file.Path

internal enum class ExportMetadata(val label: String, val code: Int) {
    None("None", 0),
    Exif("EXIF without GPS", 1),
    ExifAndGps("EXIF and GPS", 2),
}

internal enum class ExportDenoise(val label: String, val code: Int) {
    Off("Off", 0),
    Bm3dCpu("BM3D CPU", 1),
    Bm3dVulkan("BM3D Vulkan", 2),
}

internal const val defaultJpegQuality = 94

internal data class ExportOptions(
    val format: ExportFormat = ExportFormat.Jpeg,
    val longestEdge: Int = 0,
    val jpegQuality: Int = defaultJpegQuality,
    val filenameTemplate: String = ExportNameTemplate.DEFAULT,
    val metadata: ExportMetadata = ExportMetadata.None,
    val denoise: ExportDenoise = ExportDenoise.Off,
)

internal data class ExportProgress(val completed: Int, val total: Int, val current: String? = null)

internal class ExportRequest : AutoCloseable {
    private val request = nativeImages.raw_request_create()

    @Volatile
    var cancelled = false
        private set

    fun cancel() {
        cancelled = true
        nativeImages.raw_request_update(request, 1L)
    }

    fun write(source: Path, target: Path, recipe: Recipe, options: ExportOptions) {
        val settings = intArrayOf(
            options.format.code, options.longestEdge, options.jpegQuality, options.metadata.code, options.denoise.code,
        )
        checkNative(nativeImages.export_photo_configured_v5(
            source.toString(), target.toString(), recipe.edit.native(), Edit.NATIVE_LENGTH.toLong(),
            settings, localWork(recipe.healing, recipe.masks), request, Luts.handle,
        ), "Could not export ${source.fileName}.")
    }

    override fun close() = nativeImages.raw_request_destroy(request)
}

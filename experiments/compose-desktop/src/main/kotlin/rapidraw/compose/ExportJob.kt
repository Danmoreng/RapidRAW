package rapidraw.compose

import java.nio.file.Path

internal enum class ExportMetadata(val label: String, val code: Int) {
    None("None", 0),
    Exif("EXIF without GPS", 1),
    ExifAndGps("EXIF and GPS", 2),
}

internal const val defaultJpegQuality = 94

internal enum class ExportCollision(val label: String) {
    Rename("Use a unique name"), Skip("Skip existing files"), Stop("Stop on a collision"),
}

internal data class ExportOptions(
    val format: ExportFormat = ExportFormat.Jpeg,
    val longestEdge: Int = 0,
    val jpegQuality: Int = defaultJpegQuality,
    val filenameTemplate: String = ExportNameTemplate.DEFAULT,
    val metadata: ExportMetadata = ExportMetadata.None,
    val denoise: Boolean = false,
    val collision: ExportCollision = ExportCollision.Rename,
)

internal data class ExportProgress(val completed: Int, val total: Int, val current: String? = null)

internal class ExportRequest(private val processingMode: ProcessingMode) : AutoCloseable {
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
            options.format.code, options.longestEdge, options.jpegQuality, options.metadata.code,
            if (options.denoise) 1 else 0, if (processingMode == ProcessingMode.PreferGpu) 1 else 0,
        )
        checkNative(nativeImages.export_photo_configured_v6(
            source.toString(), target.toString(), recipe.edit.native(), Edit.NATIVE_LENGTH.toLong(),
            settings, localWork(recipe.healing, recipe.masks), request, Luts.handle,
        ), "Could not export ${source.fileName}.")
    }

    override fun close() = nativeImages.raw_request_destroy(request)
}

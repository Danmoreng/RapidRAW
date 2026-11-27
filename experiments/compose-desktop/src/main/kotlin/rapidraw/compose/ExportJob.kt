package rapidraw.compose

import java.nio.file.Path

internal data class ExportOptions(
    val format: ExportFormat = ExportFormat.Jpeg,
    val longestEdge: Int = 0,
    val jpegQuality: Int = 94,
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

    fun write(source: Path, target: Path, edit: Edit, options: ExportOptions) {
        val settings = intArrayOf(options.format.code, options.longestEdge, options.jpegQuality)
        checkNative(nativeImages.export_photo_configured(
            source.toString(), target.toString(), edit.native(), Edit.NATIVE_LENGTH.toLong(), settings, request,
        ), "Could not export ${source.fileName}.")
    }

    override fun close() = nativeImages.raw_request_destroy(request)
}

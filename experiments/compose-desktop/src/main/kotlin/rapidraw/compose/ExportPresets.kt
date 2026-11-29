package rapidraw.compose

import com.sun.jna.Platform
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.Properties

internal class ExportNameTemplate private constructor(private val pattern: String) {
    val needsCaptureTime: Boolean get() = tokens.findAll(pattern).any { it.groupValues[1] in dates }

    fun stem(originalName: String, sequence: Int, total: Int, captureTime: LocalDateTime?): String {
        val number = originalName.takeLastWhile { it in '0'..'9' }
        val expanded = tokens.replace(pattern) { match ->
            when (val token = match.groupValues[1]) {
                "original_filename" -> originalName
                "original_filename_number" -> number
                "sequence" -> sequence.toString().padStart(total.toString().length, '0')
                else -> captureTime?.format(checkNotNull(dates[token])).orEmpty()
            }
        }
        return safeStem(expanded).ifEmpty { safeStem(originalName).ifEmpty { "image" } }
    }

    companion object {
        const val DEFAULT = "{original_filename}"
        private val tokens = Regex("""\{([A-Za-z_]+)\}""")
        private const val windowsReservedCharacters = """<>:"|?*"""
        private val windowsDeviceName = Regex("(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])", RegexOption.IGNORE_CASE)
        private val dates = mapOf("YYYY" to "uuuu", "MM" to "MM", "DD" to "dd", "hh" to "HH", "mm" to "mm", "ss" to "ss")
            .mapValues { (_, pattern) -> DateTimeFormatter.ofPattern(pattern, Locale.ROOT) }
        val tokenNames = listOf("original_filename", "original_filename_number", "sequence") + dates.keys

        fun parse(value: String): ExportNameTemplate? {
            val pattern = value.trim()
            if (pattern.isEmpty() || pattern.toByteArray().size > 180 || pattern.any(::forbidden)) return null
            if (tokens.findAll(pattern).any { it.groupValues[1] !in tokenNames }) return null
            if (tokens.replace(pattern, "").any { it == '{' || it == '}' } || pattern.all { it == '.' }) return null
            return ExportNameTemplate(pattern)
        }

        private fun forbidden(char: Char): Boolean = char == '/' || char == '\\' || Character.isISOControl(char)

        private fun safeStem(text: String): String {
            val windows = Platform.isWindows()
            val stem = buildString {
                var bytes = 0
                for (point in text.trim().codePoints().toArray()) {
                    val char = point.toChar()
                    val replace = point <= Char.MAX_VALUE.code &&
                        (forbidden(char) || windows && char in windowsReservedCharacters)
                    val part = if (replace) "_" else Character.toString(point)
                    bytes += part.toByteArray().size
                    if (bytes > 220) break
                    append(part)
                }
            }.trim().trim('.')
            val baseName = stem.substringBefore('.').trimEnd()
            return if (windows && windowsDeviceName.matches(baseName)) "_$stem" else stem
        }
    }
}

private val exifTime = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

internal fun parseExifTime(text: String?): LocalDateTime? =
    text?.let { runCatching { LocalDateTime.parse(it, exifTime) }.getOrNull() }

internal fun exportCaptureTime(path: Path): LocalDateTime {
    val data = ByteArray(20)
    checkNative(nativeImages.export_capture_time(path.toString(), data), "Could not read the capture time.")
    val text = data.toString(Charsets.US_ASCII).trimEnd('\u0000')
    return parseExifTime(text) ?: LocalDateTime.ofInstant(Files.getLastModifiedTime(path).toInstant(), ZoneId.systemDefault())
}

internal object ExportPresets {
    private const val SUFFIX = ".properties"
    private val directory get() = composeConfigDirectory.resolve("export-presets")

    fun names(): List<String> = try {
        Files.list(directory).use { files ->
            files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(SUFFIX) }
                .map { it.fileName.toString().removeSuffix(SUFFIX) }
                .filter(Presets::validName).sorted().toList()
        }
    } catch (_: NoSuchFileException) {
        emptyList()
    }

    fun load(name: String): ExportOptions {
        require(Presets.validName(name))
        val path = directory.resolve(name.trim() + SUFFIX)
        val values = Properties().apply { Files.newBufferedReader(path).use(::load) }
        require(values.getProperty("version") == "1") { "Unsupported export preset version." }
        val format = ExportFormat.entries.firstOrNull { it.name == values.getProperty("format") }
        val size = values.getProperty("longestEdge")?.toIntOrNull()
        val quality = values.getProperty("jpegQuality")?.toIntOrNull()
        val metadata = ExportMetadata.entries.firstOrNull { it.name == values.getProperty("metadata") }
        val denoise = when (values.getProperty("denoise", "Off")) {
            "Off" -> false
            "Bm3dCpu", "Bm3dVulkan" -> true
            else -> null
        }
        val template = values.getProperty("filenameTemplate").orEmpty()
        val collision = ExportCollision.entries.firstOrNull {
            it.name == values.getProperty("collision", ExportCollision.Rename.name)
        }
        val colorSpace = ExportColorSpace.entries.firstOrNull {
            it.name == values.getProperty("colorSpace", ExportColorSpace.Srgb.name)
        }
        require(format != null && size != null && size >= 0 && quality != null && quality in 1..100 &&
            metadata != null && denoise != null && collision != null && colorSpace != null &&
            ExportNameTemplate.parse(template) != null) {
            "Export preset is damaged."
        }
        return ExportOptions(format, size, quality, template, metadata, denoise, collision, colorSpace)
    }

    fun save(name: String, options: ExportOptions) {
        require(Presets.validName(name))
        require(ExportNameTemplate.parse(options.filenameTemplate) != null)
        val folder = Files.createDirectories(directory)
        val values = Properties().apply {
            setProperty("version", "1")
            setProperty("format", options.format.name)
            setProperty("longestEdge", options.longestEdge.toString())
            setProperty("jpegQuality", options.jpegQuality.toString())
            setProperty("filenameTemplate", options.filenameTemplate)
            setProperty("metadata", options.metadata.name)
            setProperty("denoise", if (options.denoise) "Bm3dCpu" else "Off")
            setProperty("collision", options.collision.name)
            setProperty("colorSpace", options.colorSpace.name)
        }
        val temporary = Files.createTempFile(folder, ".export-", ".tmp")
        try {
            Files.newBufferedWriter(temporary).use { values.store(it, null) }
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
            // Link the complete file under its save name, without replacing another preset.
            Files.createLink(folder.resolve(name.trim() + SUFFIX), temporary)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}

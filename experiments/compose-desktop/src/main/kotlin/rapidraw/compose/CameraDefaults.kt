package rapidraw.compose

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.Locale
import java.util.Properties

private val cameraWhitespace = Regex("\\s+")

internal fun cameraLabel(make: String?, model: String?): String? {
    val maker = make.orEmpty().trim().replace(cameraWhitespace, " ")
    val name = model.orEmpty().trim().replace(cameraWhitespace, " ").takeIf(String::isNotEmpty) ?: return null
    return if (maker.isEmpty() || name.equals(maker, ignoreCase = true) || name.startsWith("$maker ", ignoreCase = true)) {
        name
    } else {
        "$maker $name"
    }
}

internal data class CameraDefaultSettings(
    val globalPreset: String? = null,
    val cameraPresets: Map<String, String?> = emptyMap(),
    val includeRaster: Boolean = false,
) {
    fun withCamera(camera: String, preset: String?, custom: Boolean): CameraDefaultSettings {
        val otherCameras = cameraPresets.filterKeys { !it.equals(camera, ignoreCase = true) }
        return copy(cameraPresets = if (custom) otherCameras + (camera to preset) else otherCameras)
    }
}

internal class CameraDefaults(val settings: CameraDefaultSettings) {
    private val byCamera = settings.cameraPresets.mapKeys { it.key.lowercase(Locale.ROOT) }
    private val presets = (settings.cameraPresets.values + settings.globalPreset)
        .filterNotNull().distinct().mapNotNull { name -> runCatching { name to Presets.load(name) }.getOrNull() }.toMap()

    val usesCameraMetadata: Boolean get() = byCamera.isNotEmpty()

    fun appliesTo(format: PhotoFormat): Boolean =
        presets.isNotEmpty() && (format == PhotoFormat.Raw || settings.includeRaster)

    fun initialEdit(format: PhotoFormat, camera: String?): Edit? {
        if (!appliesTo(format)) return null
        val key = camera?.lowercase(Locale.ROOT)
        val name = if (key != null && byCamera.containsKey(key)) byCamera[key] else settings.globalPreset
        return name?.let(presets::get)?.applyTo(Edit(), raw = format == PhotoFormat.Raw)
    }
}

internal object CameraDefaultsStore {
    private val path get() = composeConfigDirectory.resolve("camera-defaults.properties")

    fun load(): CameraDefaultSettings {
        val values = Properties()
        try {
            Files.newInputStream(path).use(values::load)
        } catch (_: NoSuchFileException) {
            return CameraDefaultSettings()
        }
        require(values.getProperty("version") == "1") { "Unsupported camera defaults version." }
        val count = values.getProperty("cameraCount")?.toIntOrNull()?.coerceIn(0, values.size) ?: 0
        fun preset(key: String) = values.getProperty(key)?.takeIf(Presets::validName)
        return CameraDefaultSettings(
            globalPreset = preset("preset"),
            cameraPresets = buildMap {
                for (index in 0 until count) {
                    val camera = values.getProperty("camera.$index")?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    put(camera, preset("preset.$index"))
                }
            },
            includeRaster = values.getProperty("includeRaster") == "true",
        )
    }

    fun save(settings: CameraDefaultSettings): CameraDefaults {
        val defaults = CameraDefaults(settings)
        val values = Properties().apply {
            setProperty("version", "1")
            settings.globalPreset?.let { setProperty("preset", it) }
            setProperty("includeRaster", settings.includeRaster.toString())
            setProperty("cameraCount", settings.cameraPresets.size.toString())
            settings.cameraPresets.entries.forEachIndexed { index, (camera, preset) ->
                setProperty("camera.$index", camera)
                preset?.let { setProperty("preset.$index", it) }
            }
        }
        writeProperties(path, values, "RapidRAW Compose camera defaults")
        return defaults
    }
}

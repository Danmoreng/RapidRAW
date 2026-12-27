package rapidraw.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sun.jna.Platform
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

internal enum class ProcessingMode(val label: String) {
    PreferGpu("Prefer GPU"),
    CpuOnly("CPU only"),
}

internal enum class RawCacheSize(val mebibytes: Int) {
    Auto((Runtime.getRuntime().maxMemory() / (3L * 1024 * 1024 * 1024)).toInt().coerceIn(1, 8) * 1024),
    Half(512), One(1024), Two(2048), Five(5120), Ten(10240), Sixteen(16384);

    val bytes get() = mebibytes * 1024L * 1024
    val label get() = when {
        this == Auto -> "Auto (${mebibytes / 1024} GiB)"
        mebibytes < 1024 -> "$mebibytes MiB"
        else -> "${mebibytes / 1024} GiB"
    }
}

internal class ProcessingPreferences {
    private val file = composeConfigDirectory.resolve("processing.properties")

    private val saved = read(file)
    var mode by mutableStateOf(ProcessingMode.entries.firstOrNull { it.name == saved.getProperty("mode") } ?: legacyMode())
        private set
    var rawCache by mutableStateOf(RawCacheSize.entries.firstOrNull { it.name == saved.getProperty("rawCache") } ?: RawCacheSize.Auto)
        private set

    init {
        apply(mode, rawCache)
    }

    fun save(mode: ProcessingMode, cache: RawCacheSize) {
        writeProperties(file, Properties().apply {
            setProperty("mode", mode.name)
            setProperty("rawCache", cache.name)
        }, "RapidRAW processing")
    }

    fun apply(mode: ProcessingMode, cache: RawCacheSize) {
        nativeImages.raw_set_gpu_preference(if (mode == ProcessingMode.PreferGpu) 1 else 0)
        this.mode = mode
        rawCache = cache
    }

    fun inference(webGpuLibrary: Path?): InferenceProvider = when {
        mode == ProcessingMode.CpuOnly -> InferenceProvider.Cpu
        Platform.isWindows() && webGpuLibrary == null -> InferenceProvider.DirectMl
        else -> InferenceProvider.WebGpu
    }

    private fun read(path: Path) = runCatching {
        Properties().apply { if (Files.isRegularFile(path)) Files.newInputStream(path).use(::load) }
    }.getOrElse { Properties() }

    private fun legacyMode(): ProcessingMode {
        val legacy = read(composeConfigDirectory.resolve("embedding-provider.properties")).getProperty("provider")
        return if (legacy == InferenceProvider.Cpu.wireName) ProcessingMode.CpuOnly else ProcessingMode.PreferGpu
    }
}

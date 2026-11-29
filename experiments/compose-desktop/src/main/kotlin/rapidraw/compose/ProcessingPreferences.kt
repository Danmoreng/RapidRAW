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

internal class ProcessingPreferences {
    private val file = composeConfigDirectory.resolve("processing.properties")

    var mode by mutableStateOf(load())
        private set

    init {
        apply(mode)
    }

    fun save(mode: ProcessingMode) {
        writeProperties(file, Properties().apply { setProperty("mode", mode.name) }, "RapidRAW processing")
    }

    fun apply(mode: ProcessingMode) {
        nativeImages.raw_set_gpu_preference(if (mode == ProcessingMode.PreferGpu) 1 else 0)
        this.mode = mode
    }

    fun inference(webGpuLibrary: Path?): InferenceProvider = when {
        mode == ProcessingMode.CpuOnly -> InferenceProvider.Cpu
        Platform.isWindows() && webGpuLibrary == null -> InferenceProvider.DirectMl
        else -> InferenceProvider.WebGpu
    }

    private fun load(): ProcessingMode {
        fun property(path: Path, name: String): String? = runCatching {
            if (!Files.isRegularFile(path)) return@runCatching null
            Properties().apply { Files.newInputStream(path).use(::load) }.getProperty(name)
        }.getOrNull()
        val saved = property(file, "mode")
        ProcessingMode.entries.firstOrNull { it.name == saved }?.let { return it }
        val legacy = property(composeConfigDirectory.resolve("embedding-provider.properties"), "provider")
        return if (legacy == InferenceProvider.Cpu.wireName) ProcessingMode.CpuOnly else ProcessingMode.PreferGpu
    }
}

package rapidraw.compose

import com.sun.jna.Platform
import java.nio.file.Path

private fun environmentPath(name: String): Path? = System.getenv(name)?.takeIf(String::isNotBlank)?.let(Path::of)

private val userHome: Path get() = Path.of(System.getProperty("user.home"))
private val windowsData: Path get() = (environmentPath("LOCALAPPDATA") ?: userHome.resolve("AppData/Local"))
    .resolve("RapidRAW Compose")

internal val composeConfigDirectory: Path
    get() = if (Platform.isWindows()) windowsData else
        (environmentPath("XDG_CONFIG_HOME") ?: userHome.resolve(".config")).resolve("rapidraw-compose")

internal val composeCacheDirectory: Path
    get() = if (Platform.isWindows()) windowsData.resolve("Cache") else
        (environmentPath("XDG_CACHE_HOME") ?: userHome.resolve(".cache")).resolve("rapidraw-compose")

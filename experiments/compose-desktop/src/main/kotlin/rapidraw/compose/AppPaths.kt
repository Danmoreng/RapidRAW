package rapidraw.compose

import com.sun.jna.Platform
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties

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

internal val catalogDirectory: Path by lazy {
    val selection = composeConfigDirectory.resolve("catalog-location.properties")
    if (!Files.exists(selection)) composeConfigDirectory else {
        val values = Properties()
        Files.newInputStream(selection).use(values::load)
        Path.of(values.getProperty("directory")).also {
            require(Files.isRegularFile(it.resolve("catalog.sqlite3"))) { "The selected catalogue is unavailable: $it" }
        }
    }
}

internal fun selectCatalogDirectory(directory: Path?) {
    val selection = composeConfigDirectory.resolve("catalog-location.properties")
    if (directory == null) {
        Files.deleteIfExists(selection)
    } else {
        writeProperties(selection, Properties().apply { setProperty("directory", directory.toAbsolutePath().toString()) },
            "Active RapidRAW catalogue")
    }
}

internal fun writeProperties(destination: Path, values: Properties, title: String) {
    Files.createDirectories(destination.parent)
    val temporary = Files.createTempFile(destination.parent, destination.fileName.toString(), ".tmp")
    try {
        Files.newOutputStream(temporary).use { values.store(it, title) }
        try {
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temporary)
    }
}

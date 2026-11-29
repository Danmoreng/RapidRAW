package rapidraw.compose

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Properties

internal data class NamedCatalogue(val name: String, val directory: Path)

internal object NamedCatalogues {
    private val registry get() = composeConfigDirectory.resolve("catalogues.properties")

    fun load(): List<NamedCatalogue> {
        val known = try {
            val values = Properties().apply { Files.newInputStream(registry).use(::load) }
            val count = values.getProperty("count")?.toIntOrNull()?.coerceIn(0, values.size) ?: 0
            (0 until count).mapNotNull { index ->
                val name = values.getProperty("name.$index")?.takeIf(::validName) ?: return@mapNotNull null
                val directory = values.getProperty("directory.$index")?.let { Path.of(it).toAbsolutePath().normalize() }
                    ?: return@mapNotNull null
                NamedCatalogue(name, directory)
            }.distinctBy(NamedCatalogue::directory)
        } catch (_: NoSuchFileException) {
            emptyList()
        }
        val defaultDirectory = composeConfigDirectory.toAbsolutePath().normalize()
        val selected = runCatching { catalogDirectory.toAbsolutePath().normalize() }.getOrNull()
        return buildList {
            add(known.firstOrNull { it.directory == defaultDirectory } ?: NamedCatalogue("Catalogue", defaultDirectory))
            addAll(known.filterNot { it.directory == defaultDirectory })
            if (selected != null && none { it.directory == selected }) {
                add(NamedCatalogue("Restored catalogue", selected))
            }
        }
    }

    fun create(name: String, parent: Path): List<NamedCatalogue> {
        val current = load()
        val label = availableName(name, current)
        val directory = Files.createTempDirectory(parent, "RapidRAW catalogue ").toAbsolutePath().normalize()
        Catalog(directory).use { it.roots() }
        return save(current + NamedCatalogue(label, directory))
    }

    fun rename(directory: Path, name: String): List<NamedCatalogue> {
        val current = load()
        val label = availableName(name, current.filterNot { it.directory == directory })
        require(current.any { it.directory == directory }) { "Catalogue was not found." }
        return save(current.map { if (it.directory == directory) it.copy(name = label) else it })
    }

    fun rememberRestored(directory: Path, name: String): List<NamedCatalogue> {
        val current = load()
        val path = directory.toAbsolutePath().normalize()
        if (current.any { it.directory == path }) return current
        return save(current + NamedCatalogue(availableName(name, current), path))
    }

    fun validName(name: String): Boolean = name.isNotBlank() && name.codePointCount(0, name.length) <= 96 &&
        name.none(Char::isISOControl)

    private fun availableName(name: String, current: List<NamedCatalogue>): String {
        val label = name.trim()
        require(validName(label)) { "Enter a catalogue name up to 96 characters." }
        require(current.none { it.name.equals(label, ignoreCase = true) }) { "A catalogue already has that name." }
        return label
    }

    private fun save(entries: List<NamedCatalogue>): List<NamedCatalogue> {
        val values = Properties().apply {
            setProperty("count", entries.size.toString())
            entries.forEachIndexed { index, entry ->
                setProperty("name.$index", entry.name)
                setProperty("directory.$index", entry.directory.toString())
            }
        }
        writeProperties(registry, values, "RapidRAW Compose catalogues")
        return entries
    }
}

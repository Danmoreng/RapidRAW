package rapidraw.compose

import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.awt.Container
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import kotlin.io.path.name
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private data class FolderNode(val folder: Path, val depth: Int)
private val folderTreeDispatcher = Dispatchers.IO.limitedParallelism(2)
private val folderOrder = compareBy<Path>({ it.name.lowercase(Locale.ROOT) }, { it.toString() })

@Composable
internal fun SourcesPanel(
    state: EditorState, workspace: WorkspaceUi, viewport: Container, chooseFolder: () -> Unit,
    modifier: Modifier = Modifier, showSettings: (() -> Unit)? = null, compact: Boolean = false,
) {
    val active = state.activeCatalogueDirectory
    val entries = state.namedCatalogues.ifEmpty { listOfNotNull(active?.let { NamedCatalogue("Catalogue", it) }) }
    val query = workspace.sourceQuery.trim()
    val paths = (workspace.layout.sources + state.catalogRoots.mapNotNull(CatalogRoot::path)).distinct()
    val roots = paths.filterNot { node -> paths.any { it != node && node.startsWith(it) } }
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.weight(1f)) { Action("Add folder…", chooseFolder, enabled = !state.catalogImporting) }
            if (showSettings != null) EditorIconButton(EditorIcon.Settings, "Settings", showSettings, enabled = !state.cropping)
        }
        if (workspace.layout.catalogueTreeOpen || query.isNotEmpty()) {
            CompactTextField(workspace.sourceQuery, { workspace.sourceQuery = it }, "Folders, albums, people")
        }
        for (entry in entries) {
            val selected = entry.directory == active
            val expanded = selected && (workspace.layout.catalogueTreeOpen || query.isNotEmpty())
            val open = {
                if (selected) {
                    state.showLibrary(true)
                    state.semantic.reset()
                    state.catalogue.browse(CatalogueScope())
                } else state.selectNamedCatalogue(entry)
            }
            WorkspaceContextArea({
                buildList {
                    if (selected) {
                        add(ContextMenuItem("Browse catalogued photos", open))
                        add(ContextMenuItem("Manage catalogue…") { state.showCatalog(!state.catalogExpanded) })
                        add(ContextMenuItem("Refresh catalogue") {
                            state.refreshCatalogRoots()
                            state.catalogue.refreshAlbums()
                            state.people.sync()
                            state.catalogue.invalidate()
                        })
                    } else add(ContextMenuItem("Open on restart", open))
                    add(ContextMenuItem("Show catalogue folder") { state.revealInFileManager(entry.directory) })
                }
            }) {
                Row(Modifier.fillMaxWidth().height(27.dp).clip(RoundedCornerShape(5.dp))
                    .background(if (selected) colors.surfaceVariant else Color.Transparent),
                    horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (selected) Action(if (expanded) "⌄" else "›", {
                        workspace.update { copy(catalogueTreeOpen = !catalogueTreeOpen) }
                    }, enabled = query.isEmpty(), horizontalPadding = 5.dp,
                        description = if (expanded) "Collapse ${entry.name}" else "Expand ${entry.name}")
                    Box(Modifier.weight(1f).height(27.dp).clickable(role = Role.Button, enabled = state.catalogTask == null,
                        onClick = open).padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
                        FullLabelTooltip(entry.directory.toString()) {
                            Text(entry.name, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (selected) Action("⋯", { state.showCatalog(!state.catalogExpanded) },
                        horizontalPadding = 4.dp, description = "Manage catalogue")
                    else if (entry.directory == state.nextCatalogue) Detail("On restart")
                }
            }
            if (expanded) {
                Column(Modifier.fillMaxWidth().padding(start = 9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FolderSources(state, workspace, roots, query, compact)
                        CatalogueSources(state, viewport, query)
                    }
                    PeopleSources(state, query)
                }
            }
        }
        if (state.nextCatalogue != null) state.catalogMessage?.let { Detail(it) }
    }
}

@Composable
private fun FolderSources(state: EditorState, workspace: WorkspaceUi, sources: List<Path>, query: String, compact: Boolean) {
    if (sources.isEmpty()) return
    val current = state.catalogue.scope?.folder ?: state.folder.takeIf { state.catalogue.scope == null && !state.semantic.visible }
    val children = remember { mutableStateMapOf<Path, List<Path>>() }
    var refresh by remember { mutableIntStateOf(0) }
    val pinned = workspace.layout.pinnedFolders.filter { saved -> sources.any(saved::startsWith) }
    val matches by produceState<List<Path>?>(null, sources, query, refresh) {
        if (query.isEmpty()) return@produceState
        value = null
        delay(130)
        value = withContext(folderTreeDispatcher) { findMatchingFolders(sources, query) }
    }
    fun isExpanded(node: FolderNode): Boolean = workspace.layout.expandedFolders[node.folder] ?: (
        current?.startsWith(node.folder) == true && (node.depth == 0 || current != node.folder)
    )
    val visible = if (query.isNotEmpty()) matches.orEmpty().map { FolderNode(it, 0) } else buildList {
        fun append(node: FolderNode) {
            add(node)
            if (isExpanded(node)) {
                for (child in children[node.folder].orEmpty()) {
                    if (child !in pinned) append(FolderNode(child, node.depth + 1))
                }
            }
        }
        for (source in pinned + sources.filterNot { it in pinned }) append(FolderNode(source, 0))
    }
    if (query.isNotEmpty() && visible.isEmpty()) {
        Detail(if (matches == null) "Looking for folders…" else "No matching folders.")
        return
    }
    val list = rememberLazyListState()
    val anchor = remember { workspace.layout.sourceTreeAnchor }
    val offset = remember { workspace.layout.sourceTreeOffset }
    var restored by remember { mutableStateOf(anchor == null) }
    LaunchedEffect(visible, query) {
        if (!restored && query.isEmpty()) {
            val index = visible.indexOfFirst { it.folder == anchor }
            if (index >= 0) {
                list.scrollToItem(index, offset)
                restored = true
            } else if (anchor == null || sources.none(anchor::startsWith)) restored = true
        }
    }
    LaunchedEffect(list, visible, restored, query) {
        if (restored && query.isEmpty()) snapshotFlow { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
            .collect { (index, scrollOffset) ->
                visible.getOrNull(index)?.folder?.let { folder ->
                    workspace.update { copy(sourceTreeAnchor = folder, sourceTreeOffset = scrollOffset) }
                }
            }
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = if (compact) 151.dp else 440.dp), state = list,
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items(visible, key = { it.folder.toString() }) { node ->
            val path = node.folder
            val open = query.isEmpty() && isExpanded(node)
            LaunchedEffect(path, open, refresh) {
                if (open && path !in children) {
                    children[path] = withContext(folderTreeDispatcher) {
                        runCatching {
                            Files.list(path).use { entries ->
                                entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.toList()
                            }.sortedWith(folderOrder)
                        }.getOrDefault(emptyList())
                    }
                }
            }
            SourceFolderRow(node, current == path, query.isEmpty() && children[path]?.isEmpty() != true,
                open, path in pinned,
                select = { if (current != path) state.openFolder(path) },
                toggle = { workspace.update { copy(expandedFolders = expandedFolders + (path to !open)) } },
                menu = {
                    buildList {
                        add(ContextMenuItem(if (path in pinned) "Unpin folder" else "Pin folder") { workspace.togglePinnedFolder(path) })
                        add(ContextMenuItem("Refresh folder") {
                            children.keys.filter { it.startsWith(path) }.forEach(children::remove)
                            refresh++
                            if (current == path) state.openFolder(path, state.selected?.name)
                        })
                        add(ContextMenuItem("Open in file manager") { state.revealInFileManager(path) })
                        if (path in workspace.layout.sources && state.catalogRoots.none { it.path == path }) {
                            add(ContextMenuItem("Remove source") { workspace.removeSource(path) })
                        }
                    }
                })
        }
    }
}

@Composable
private fun SourceFolderRow(
    node: FolderNode, current: Boolean, canExpand: Boolean, open: Boolean, pinned: Boolean,
    select: () -> Unit, toggle: () -> Unit, menu: () -> List<ContextMenuItem>,
) {
    val colors = MaterialTheme.colorScheme
    val path = node.folder
    val label = path.fileName?.toString() ?: path.toString()
    WorkspaceContextArea(menu) {
        Row(Modifier.fillMaxWidth().height(25.dp).clip(RoundedCornerShape(5.dp))
            .background(if (current) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
            .padding(start = 2.dp + 10.dp * node.depth.coerceAtMost(7), end = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                if (canExpand) {
                    Text(if (open) "⌄" else "›", color = colors.onSurfaceVariant,
                        modifier = Modifier.clickable(role = Role.Button, onClick = toggle).padding(horizontal = 5.dp)
                            .semantics { contentDescription = if (open) "Collapse $label" else "Expand $label" })
                }
            }
            Box(Modifier.weight(1f).height(25.dp).clickable(role = Role.Button, onClick = select)
                .semantics { selected = current; contentDescription = path.toString() },
                contentAlignment = Alignment.CenterStart) {
                Text(label, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (pinned) Detail("★")
        }
    }
}

private suspend fun findMatchingFolders(roots: List<Path>, query: String): List<Path> = coroutineScope {
    val matches = linkedSetOf<Path>()
    for (root in roots) {
        ensureActive()
        try {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    ensureActive()
                    if (dir != root && dir.name.startsWith('.')) return FileVisitResult.SKIP_SUBTREE
                    if (dir.name.contains(query, ignoreCase = true)) matches.add(dir)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        } catch (_: IOException) {
            continue
        }
    }
    matches.sortedWith(folderOrder)
}

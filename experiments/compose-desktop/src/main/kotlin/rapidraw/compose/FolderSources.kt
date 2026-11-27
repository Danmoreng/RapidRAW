package rapidraw.compose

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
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
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.name
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class FolderNode(val source: Path, val folder: Path, val depth: Int)
private val folderTreeDispatcher = Dispatchers.IO.limitedParallelism(2)

@Composable
internal fun FolderSources(
    workspace: WorkspaceUi,
    currentFolder: Path?,
    openFolder: (Path) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val sources = workspace.layout.sources
    if (sources.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val expanded = remember { mutableStateMapOf<Path, Boolean>() }
    val children = remember { mutableStateMapOf<Path, List<Path>>() }
    fun isExpanded(node: FolderNode): Boolean = expanded[node.folder] ?: (
        currentFolder?.startsWith(node.folder) == true && (node.depth == 0 || currentFolder != node.folder)
    )
    val visible = buildList {
        fun append(node: FolderNode) {
            add(node)
            if (isExpanded(node)) {
                for (child in children[node.folder].orEmpty()) append(FolderNode(node.source, child, node.depth + 1))
            }
        }
        for (source in sources) append(FolderNode(source, source, 0))
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("Sources", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 4.dp))
        val list = if (compact) Modifier.fillMaxWidth().heightIn(max = 144.dp) else Modifier.fillMaxWidth().weight(1f)
        LazyColumn(list, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(visible, key = { it.source to it.folder }) { node ->
                val path = node.folder
                val label = path.fileName?.toString() ?: path.toString()
                val open = isExpanded(node)
                val selectedFolder = currentFolder == path
                LaunchedEffect(path, open) {
                    if (open && path !in children) {
                        children[path] = withContext(folderTreeDispatcher) {
                            runCatching {
                                Files.list(path).use { entries ->
                                    entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                                        .toList()
                                }.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.name }))
                            }.getOrDefault(emptyList())
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().height(26.dp).clip(RoundedCornerShape(5.dp))
                        .background(if (selectedFolder) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
                        .padding(start = 3.dp + 11.dp * node.depth.coerceAtMost(7), end = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(19.dp), contentAlignment = Alignment.Center) {
                        if (children[path]?.isEmpty() != true) {
                            Text(
                                if (open) "⌄" else "›",
                                color = colors.onSurfaceVariant,
                                modifier = Modifier
                                    .clickable(role = Role.Button) {
                                        expanded[path] = !open
                                        if (open) children.remove(path)
                                    }
                                    .padding(horizontal = 5.dp)
                                    .semantics { contentDescription = if (open) "Collapse $label" else "Expand $label" },
                            )
                        }
                    }
                    Box(
                        Modifier.weight(1f).height(26.dp).clickable(role = Role.Button) {
                            if (!selectedFolder) openFolder(path)
                        }.semantics {
                            selected = selectedFolder
                            contentDescription = path.toString()
                        },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(label, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                            fontWeight = if (selectedFolder) FontWeight.SemiBold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (node.depth == 0) {
                        Action("×", { workspace.removeSource(path) }, description = "Remove $label from sources",
                            horizontalPadding = 4.dp)
                    }
                }
            }
        }
    }
}

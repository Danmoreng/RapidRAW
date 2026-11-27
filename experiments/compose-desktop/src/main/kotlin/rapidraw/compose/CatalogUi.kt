package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun CatalogPanel(
    state: EditorState,
    relink: (CatalogRoot) -> Unit,
    backup: () -> Unit,
    restore: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val idle = state.catalogTask == null
    val plan = state.catalogPlan
    val progress = state.catalogImport
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(colors.background).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (state.catalogRoot == null && state.folder != null) {
                if (plan == null) Action("Review folder import", state::planCatalogImport, enabled = idle)
                else if (!state.catalogImporting) {
                    val label = when {
                        progress?.blocked?.let { it > 0 } == true -> "Retry blocked photos"
                        progress != null -> "Resume import"
                        else -> "Import into catalogue"
                    }
                    Action(label, state::startCatalogImport, enabled = idle)
                }
            }
            if (state.catalogImporting) Action("Pause import", state::pauseCatalog)
            Action("Back up…", backup, enabled = idle && state.catalogRoots.isNotEmpty())
            Action("Restore backup…", restore, enabled = idle)
            if (state.catalogRestored != null) {
                Action("Use restored catalogue on restart", state::useRestoredCatalog, enabled = idle)
            }
            if (state.usingRestoredCatalog) {
                Action("Use original catalogue on restart", state::useDefaultCatalog, enabled = idle)
            }
        }
        plan?.takeUnless { progress?.ready == true }?.let {
            Detail("${it.photos} photos · ${it.composeSidecars} Compose, ${it.rapidRawSidecars} RapidRAW and ${it.xmpSidecars} XMP sidecars")
            it.warnings.firstOrNull()?.let { warning -> Detail(warning) }
        }
        progress?.takeUnless { it.ready }?.let {
            Detail("${it.completed} / ${it.photos} photos imported · ${it.blocked} blocked")
        }
        progress?.errors?.firstOrNull()?.let { Detail(it, error = true) }
        state.catalogTask?.let { Detail(it) }
        state.catalogMessage?.let { Detail(it) }
        if (state.catalogRoots.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().heightIn(max = 104.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for (root in state.catalogRoots) {
                    val active = root.id == state.catalogRoot
                    val path = root.path?.toString() ?: "Folder location needed"
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(root.label, color = colors.onSurface, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            when {
                                root.phase != "ready" -> "$path · Import pending"
                                active -> "$path · Open"
                                else -> path
                            },
                            Modifier.weight(1f), color = colors.onSurfaceVariant, maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodySmall,
                        )
                        if (root.phase == "ready") Action("Relink…", { relink(root) }, enabled = idle)
                    }
                }
            }
        }
    }
}

package rapidraw.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
internal fun ShortcutSettings() {
    var search by remember { mutableStateOf("") }
    val query = search.trim()
    val colors = MaterialTheme.colorScheme
    val matches = EditorShortcuts.all.filter { entry ->
        query.isBlank() || listOf(entry.title, entry.group.title, entry.display).any { it.contains(query, ignoreCase = true) }
    }
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth().shortcutTextEntry(),
        label = { Text("Search shortcuts") }, singleLine = true)
    for (group in ShortcutGroup.entries) {
        val keys = matches.filter { it.group == group }
        if (keys.isEmpty()) continue
        Island(Modifier.fillMaxWidth()) {
            PanelTitle(group.title)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (action in keys) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(action.title, Modifier.weight(1f), color = colors.onSurface, style = MaterialTheme.typography.bodySmall)
                        Text(action.display, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
    if (matches.isEmpty()) Detail("No matching shortcuts.")
}

package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun CompactTextField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    placeholder: String = label,
    enabled: Boolean = true,
    isError: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = 1,
    emphasizePlaceholder: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodySmall
    val shape = RoundedCornerShape(5.dp)
    val outline = when {
        isError -> colors.error
        focused -> colors.primary
        else -> colors.outline.copy(alpha = 0.54f)
    }
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.shortcutTextEntry().onFocusChanged { focused = it.isFocused }
            .semantics {
                contentDescription = label
                if (isError) error("Invalid $label")
            },
        enabled = enabled,
        textStyle = style.copy(color = colors.onSurface.copy(alpha = if (enabled) 1f else 0.5f)),
        cursorBrush = SolidColor(colors.primary),
        singleLine = maxLines == 1,
        minLines = minLines,
        maxLines = maxLines,
        decorationBox = { field ->
            Box(Modifier.fillMaxWidth().heightIn(min = 26.dp).clip(shape)
                .background(colors.surfaceVariant).border(1.dp, outline, shape)
                .padding(horizontal = 7.dp, vertical = 4.dp),
                contentAlignment = if (maxLines == 1) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(placeholder, color = if (emphasizePlaceholder) colors.primary else colors.onSurfaceVariant,
                        style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                field()
            }
        },
    )
}

@Composable
internal fun CompactCheckOption(
    label: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier.clip(RoundedCornerShape(4.dp))
            .background(if (focused) colors.surfaceVariant else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 23.dp).padding(horizontal = 3.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompactCheckMark(checked, enabled = enabled)
        Text(label, color = colors.onSurface.copy(alpha = if (enabled) 1f else 0.5f),
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun CompactCheckMark(checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(3.dp)
    val outline = (if (checked) colors.primary else colors.outline).copy(alpha = if (enabled) 0.75f else 0.35f)
    Canvas(modifier.size(14.dp).clip(shape)
        .background(if (checked) colors.primary.copy(alpha = 0.12f) else colors.surfaceVariant)
        .border(1.dp, outline, shape)) {
        if (checked) {
            val start = Offset(size.width * 0.23f, size.height * 0.51f)
            val middle = Offset(size.width * 0.43f, size.height * 0.70f)
            val end = Offset(size.width * 0.78f, size.height * 0.34f)
            drawLine(outline, start, middle, 1.5.dp.toPx(), cap = StrokeCap.Round)
            drawLine(outline, middle, end, 1.5.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

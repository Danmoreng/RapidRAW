package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The typography and island layout are adapted from DiffusionDesk (MIT).
// See THIRD_PARTY_NOTICES.md for attribution and license.
// Colors come from RapidRAW's dark theme in src/utils/themes.ts.
internal const val photoMatteChannel = 35
internal const val windowBackgroundRgb = 0x181818

private val darkIslands = darkColorScheme(
    background = Color(0xFF000000 or windowBackgroundRgb.toLong()),
    surface = Color(0xFF232323),
    surfaceVariant = Color(0xFF2B2B2B),
    primary = Color.White,
    onPrimary = Color.Black,
    onSurface = Color(0xFFE8EAED),
    onSurfaceVariant = Color(0xFF9E9E9E),
    outline = Color(0xFF9E9E9E),
    outlineVariant = Color(0xFF2D2D2D),
    error = Color(0xFFFF6B68),
)

private val desktopTypography = Typography(
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 20.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 18.sp),
    bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 16.sp),
    labelMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 16.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 15.sp, lineHeight = 21.sp),
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 17.sp, lineHeight = 23.sp),
)

internal val islandGap = 8.dp

internal val LocalShowEditedBadges = staticCompositionLocalOf { true }

@Composable
internal fun IslandsTheme(showEditedBadges: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalShowEditedBadges provides showEditedBadges) {
        MaterialTheme(colorScheme = darkIslands, typography = desktopTypography, content = content)
    }
}

@Composable
internal fun Island(
    modifier: Modifier = Modifier,
    padding: Dp = 12.dp,
    spacing: Dp = islandGap,
    shape: Shape = RoundedCornerShape(10.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

@Composable
internal fun SidebarTabs(selectedIndex: Int, tabs: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    PrimaryTabRow(
        selectedTabIndex = selectedIndex.coerceAtLeast(0),
        containerColor = colors.surface,
        indicator = {
            if (selectedIndex >= 0) TabRowDefaults.PrimaryIndicator(
                modifier = Modifier.tabIndicatorOffset(selectedIndex, matchContentSize = true),
                color = colors.primary,
            )
        },
        tabs = tabs,
    )
}

@Composable
internal fun ToolPanel(
    section: ToolSection,
    workspace: WorkspaceUi,
    state: EditorState,
    title: String = section.label,
    content: @Composable ColumnScope.() -> Unit,
) {
    val expanded = section in workspace.layout.expanded
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(7.dp)
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()

    Column(Modifier.fillMaxWidth().clip(shape).background(colors.surface).border(1.dp, colors.outlineVariant, shape)) {
        val canReset = !state.cropping && state.edit.resetSection(section) != state.edit
        WorkspaceContextArea(
            items = { listOf(ContextMenuItem("Reset ${title.lowercase()}") { state.resetSection(section, title) }) },
            enabled = canReset,
        ) {
            Row(
                Modifier.fillMaxWidth().height(31.dp)
                    .background(if (hovered) colors.outlineVariant else colors.surfaceVariant)
                    .hoverable(interactions)
                    .clickable(role = Role.Button) { workspace.toggle(section) }
                    .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                    .padding(horizontal = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, color = colors.onSurface, style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold)
                Canvas(Modifier.size(9.dp)) {
                    val color = colors.onSurfaceVariant
                    val start = if (expanded) Offset(0f, size.height * 0.35f) else Offset(size.width * 0.35f, 0f)
                    val mid = if (expanded) Offset(size.width / 2f, size.height * 0.70f) else Offset(size.width * 0.70f, size.height / 2f)
                    val end = if (expanded) Offset(size.width, start.y) else Offset(start.x, size.height)
                    drawLine(color, start, mid, strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(color, mid, end, strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
                }
            }
        }
        if (expanded) {
            HorizontalDivider(color = colors.outlineVariant)
            Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        }
    }
}

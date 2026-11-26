package rapidraw.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Dark palette, typography, and island layout adapted from DiffusionDesk (MIT).
// See THIRD_PARTY_NOTICES.md for attribution and license.
private val darkIslands = darkColorScheme(
    background = Color(0xFF30313A),
    surface = Color(0xFF25262B),
    surfaceVariant = Color(0xFF30323A),
    primary = Color(0xFF56A8F5),
    onPrimary = Color(0xFF102334),
    onSurface = Color(0xFFDCDEE4),
    onSurfaceVariant = Color(0xFFB6BAC3),
    outline = Color(0xFF626873),
    outlineVariant = Color(0xFF3B3E46),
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

@Composable
internal fun IslandsTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkIslands, typography = desktopTypography, content = content)
}

@Composable
internal fun Island(
    modifier: Modifier = Modifier,
    padding: Dp = 12.dp,
    spacing: Dp = islandGap,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

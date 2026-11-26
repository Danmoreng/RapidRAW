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

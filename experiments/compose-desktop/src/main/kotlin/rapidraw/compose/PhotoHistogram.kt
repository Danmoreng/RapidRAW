package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.sqrt

internal class PhotoHistogram(private val counts: IntArray) {
    companion object {
        const val BINS = 128
        const val WORDS = 3 * BINS + 3
    }

    private val peak = (0 until 3 * BINS).maxOf { counts[it] }.coerceAtLeast(1)
    private val total = counts[3 * BINS + 2].coerceAtLeast(1)

    val clippedShadows: Float get() = counts[3 * BINS] * 100f / total
    val clippedHighlights: Float get() = counts[3 * BINS + 1] * 100f / total

    fun height(channel: Int, bin: Int): Float = sqrt(counts[channel * BINS + bin].toFloat() / peak)
}

private val channelColors = listOf(Color(0xFFF17872), Color(0xFF7FC788), Color(0xFF79A7ED))

@Composable
internal fun HistogramPlot(histogram: PhotoHistogram?) {
    val colors = MaterialTheme.colorScheme
    Canvas(
        Modifier.fillMaxWidth().height(88.dp).clip(RoundedCornerShape(5.dp))
            .background(colors.background)
            .semantics { contentDescription = "RGB histogram" },
    ) {
        for (division in 1..3) {
            val x = size.width * division / 4f
            drawLine(colors.outlineVariant, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
        }
        histogram ?: return@Canvas
        for ((channel, color) in channelColors.withIndex()) {
            val plot = Path().apply {
                moveTo(0f, size.height)
                for (bin in 0 until PhotoHistogram.BINS) {
                    val x = bin * size.width / (PhotoHistogram.BINS - 1)
                    lineTo(x, size.height * (1f - histogram.height(channel, bin) * 0.94f))
                }
                lineTo(size.width, size.height)
                close()
            }
            drawPath(plot, color, alpha = 0.55f)
        }
    }
}

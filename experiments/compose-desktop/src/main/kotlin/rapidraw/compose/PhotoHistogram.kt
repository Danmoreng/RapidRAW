package rapidraw.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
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

private enum class AnalysisTab(val label: String, val description: String, val scope: ScopeKind? = null) {
    Histogram("Hist.", "RGB histogram"),
    Waveform("Wave", "RGB waveform", ScopeKind.Rgb),
    Parade("Parade", "RGB parade", ScopeKind.Parade),
    Vector("Vector", "Vectorscope", ScopeKind.Vectorscope),
}

@Composable
internal fun PhotoAnalysis(viewport: NativeViewport) {
    var tab by remember(viewport) { mutableStateOf(AnalysisTab.Histogram) }
    val selection = tab.scope?.let { ScopeSelection(it) }
    DisposableEffect(viewport, selection) {
        viewport.selectScope(selection)
        onDispose { viewport.selectScope(null) }
    }
    SidebarTabs(tab.ordinal) {
        for (choice in AnalysisTab.entries) {
            Tab(
                selected = tab == choice, onClick = { tab = choice },
                modifier = Modifier.semantics { contentDescription = choice.description },
            ) {
                Text(choice.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
    }
    if (selection == null) {
        HistogramPlot(viewport.histogram)
    } else {
        val scope = viewport.scope?.takeIf { it.selection == selection }
        val bitmap = remember(scope) {
            scope?.let {
                val rgba = it.rgba
                val image = BufferedImage(PhotoScope.SIDE, PhotoScope.SIDE, BufferedImage.TYPE_INT_ARGB)
                val pixels = (image.raster.dataBuffer as DataBufferInt).data
                for (index in pixels.indices) {
                    val offset = index * 4
                    val red = rgba[offset].toInt() and 255
                    val green = rgba[offset + 1].toInt() and 255
                    val blue = rgba[offset + 2].toInt() and 255
                    val alpha = rgba[offset + 3].toInt() and 255
                    pixels[index] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                }
                image.toComposeImageBitmap()
            }
        }
        val plot = Modifier.fillMaxWidth().height(if (tab == AnalysisTab.Vector) 144.dp else 112.dp)
            .clip(RoundedCornerShape(5.dp)).background(MaterialTheme.colorScheme.background)
        if (bitmap == null) {
            Canvas(plot.semantics { contentDescription = "${tab.description} awaiting image" }) {}
        } else {
            Image(bitmap, tab.description, plot,
                contentScale = if (tab == AnalysisTab.Vector) ContentScale.Fit else ContentScale.FillBounds)
        }
    }
}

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

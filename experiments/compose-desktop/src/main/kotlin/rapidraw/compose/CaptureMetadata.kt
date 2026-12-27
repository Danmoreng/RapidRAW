package rapidraw.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Container
import java.text.NumberFormat
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class CaptureMetadata(
    val date: String? = null,
    val camera: String? = null,
    val lens: String? = null,
    val aperture: Double? = null,
    val exposureTime: Double? = null,
    val iso: Int? = null,
    val focalLength: Double? = null,
) {
    fun accepts(photo: CaptureMetadata): Boolean =
        (date == null || photo.date?.startsWith(date) == true) &&
            (camera == null || camera == photo.camera) &&
            (lens == null || lens == photo.lens) && (aperture == null || aperture == photo.aperture) &&
            (exposureTime == null || exposureTime == photo.exposureTime) && (iso == null || iso == photo.iso) &&
            (focalLength == null || focalLength == photo.focalLength)

    fun matchesText(query: String): Boolean =
        listOfNotNull(date, camera, lens).any { it.contains(query, ignoreCase = true) }

    fun writeTo(json: JsonObjectBuilder) {
        date?.let { json.put("capture_date", it) }
        camera?.let { json.put("camera", it) }
        lens?.let { json.put("lens", it) }
        aperture?.let { json.put("aperture", it) }
        exposureTime?.let { json.put("exposure_time", it) }
        iso?.let { json.put("iso", it) }
        focalLength?.let { json.put("focal_length", it) }
    }

    companion object {
        fun read(exif: JsonObject): CaptureMetadata = CaptureMetadata(
            exif["capture_date"]?.jsonPrimitive?.contentOrNull, exif["camera"]?.jsonPrimitive?.contentOrNull,
            exif["lens"]?.jsonPrimitive?.contentOrNull,
            exif["aperture"]?.jsonPrimitive?.doubleOrNull, exif["exposure_time"]?.jsonPrimitive?.doubleOrNull,
            exif["iso"]?.jsonPrimitive?.intOrNull, exif["focal_length"]?.jsonPrimitive?.doubleOrNull,
        )
    }
}

internal data class CaptureChoices(
    val dates: List<String> = emptyList(),
    val cameras: List<String> = emptyList(),
    val lenses: List<String> = emptyList(),
    val apertures: List<Double> = emptyList(),
    val exposureTimes: List<Double> = emptyList(),
    val isoValues: List<Double> = emptyList(),
    val focalLengths: List<Double> = emptyList(),
) {
    companion object {
        fun from(metadata: List<CaptureMetadata>): CaptureChoices {
            return CaptureChoices(
                metadata.mapNotNull(CaptureMetadata::date).distinct().sortedDescending(),
                metadata.mapNotNull(CaptureMetadata::camera).distinct().sorted(),
                metadata.mapNotNull(CaptureMetadata::lens).distinct().sorted(),
                metadata.mapNotNull(CaptureMetadata::aperture).distinct().sorted(),
                metadata.mapNotNull(CaptureMetadata::exposureTime).distinct().sorted(),
                metadata.mapNotNull { it.iso?.toDouble() }.distinct().sorted(),
                metadata.mapNotNull(CaptureMetadata::focalLength).distinct().sorted(),
            )
        }
    }
}

internal enum class ExposureFilter(
    val label: String,
    val selected: (CaptureMetadata) -> Double?,
    val choices: (CaptureChoices) -> List<Double>,
    val update: (CaptureMetadata, Double?) -> CaptureMetadata,
    val format: (Double) -> String,
) {
    Aperture("Aperture", CaptureMetadata::aperture, CaptureChoices::apertures,
        { filter, value -> filter.copy(aperture = value) }, { "ƒ/${captureNumber(it)}" }),
    Shutter("Shutter speed", CaptureMetadata::exposureTime, CaptureChoices::exposureTimes,
        { filter, value -> filter.copy(exposureTime = value) }, ::captureShutter),
    Iso("ISO", { it.iso?.toDouble() }, CaptureChoices::isoValues,
        { filter, value -> filter.copy(iso = value?.toInt()) }, { "ISO ${it.toInt()}" }),
    FocalLength("Focal length", CaptureMetadata::focalLength, CaptureChoices::focalLengths,
        { filter, value -> filter.copy(focalLength = value) }, { "${captureNumber(it)} mm" }),
}

private fun captureNumber(value: Double): String = NumberFormat.getNumberInstance().apply {
    maximumFractionDigits = 9
    isGroupingUsed = false
}.format(value)

private fun captureShutter(seconds: Double): String {
    if (seconds < 1.0) {
        val reciprocal = 1.0 / seconds
        val denominator = reciprocal.roundToLong()
        if (abs(reciprocal - denominator) < 1e-7) return "1/$denominator s"
    }
    return "${captureNumber(seconds)} s"
}

@Composable
internal fun AddExposureFilter(state: EditorState, viewport: Container, choices: CaptureChoices) {
    val filter = state.captureFilter
    val available = ExposureFilter.entries.filter { it.selected(filter) == null }
    var expanded by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<ExposureFilter?>(null) }
    Box {
        Action("+ Filter", { picker = null; expanded = true }, enabled = available.isNotEmpty(),
            description = "Add an EXIF filter")
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(190.dp)) {
            val field = picker
            if (field == null) {
                for (item in available) {
                    EditorDropdownItem(item.label, selected = false) { picker = item }
                }
            } else {
                EditorDropdownItem("‹ Add filter", selected = false) { picker = null }
                val values = field.choices(choices)
                if (values.isEmpty()) Detail("No ${field.label.lowercase()} values available.")
                for (value in values) {
                    EditorDropdownItem(field.format(value), selected = false) {
                        expanded = false
                        state.filterByCapture(field.update(state.captureFilter, value))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ActiveExposureFilters(state: EditorState, viewport: Container, choices: CaptureChoices) {
    for (field in ExposureFilter.entries) {
        val current = field.selected(state.captureFilter) ?: continue
        var expanded by remember(field) { mutableStateOf(false) }
        Box {
            Action("${field.format(current)} ▾", { expanded = true }, selected = true,
                description = "${field.label} filter: ${field.format(current)}")
            EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(190.dp)) {
                EditorDropdownItem("Remove filter", selected = false) {
                    expanded = false
                    state.filterByCapture(field.update(state.captureFilter, null))
                }
                for (value in (field.choices(choices) + current).distinct().sorted()) {
                    EditorDropdownItem(field.format(value), selected = current == value) {
                        expanded = false
                        state.filterByCapture(field.update(state.captureFilter, value))
                    }
                }
            }
        }
    }
}

@Composable
internal fun CaptureFilters(state: EditorState, viewport: Container, choices: CaptureChoices) {
    val filter = state.captureFilter
    val dates = remember(choices.dates) {
        choices.dates.groupBy { it.take(7) }.flatMap { (month, days) -> listOf(month) + days }
    }
    CaptureMenu("All dates", "Date", filter.date, dates, viewport) {
        state.filterByCapture(filter.copy(date = it))
    }
    CaptureMenu("All cameras", "Camera", filter.camera, choices.cameras, viewport) {
        state.filterByCapture(filter.copy(camera = it))
    }
    CaptureMenu("All lenses", "Lens", filter.lens, choices.lenses, viewport) {
        state.filterByCapture(filter.copy(lens = it))
    }
}

@Composable
private fun CaptureMenu(
    any: String, category: String, selected: String?, choices: List<String>, viewport: Container,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        val label = selected?.let { if (it.length <= 16) it else "${it.take(15)}…" } ?: category
        Action("$label ▾", { expanded = true }, enabled = choices.isNotEmpty() || selected != null,
            selected = selected != null, description = "$category filter, ${selected ?: any}")
        EditorDropdown(expanded, { expanded = false }, viewport, Modifier.width(260.dp)) {
            EditorDropdownItem(any, selected = selected == null) {
                onSelect(null)
                expanded = false
            }
            for (choice in choices) {
                EditorDropdownItem(choice, selected = choice == selected) {
                    onSelect(choice)
                    expanded = false
                }
            }
        }
    }
}

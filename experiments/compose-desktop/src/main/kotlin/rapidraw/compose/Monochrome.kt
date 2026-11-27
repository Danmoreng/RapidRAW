package rapidraw.compose

// Keep the order in sync with FilmResponse in the shared Rust renderer.
internal enum class FilmResponse(val label: String) {
    Neutral("Neutral"),
    Panchromatic("Panchromatic"),
    Balanced("Balanced"),
    OrthoPanchromatic("Ortho-panchromatic"),
    ExtendedRed("Extended red"),
    Orthochromatic("Orthochromatic"),
    Infrared("Infrared"),
}

internal data class MonochromeToning(
    val shadowHue: Float = 0f,
    val shadowSaturation: Float = 0f,
    val highlightHue: Float = 0f,
    val highlightSaturation: Float = 0f,
    val balance: Float = 0f,
)

internal data class Monochrome(
    val enabled: Boolean = false,
    val film: FilmResponse = FilmResponse.Neutral,
    val filterHue: Float = 0f,
    val filterStrength: Float = 0f,
    val mix: List<Float> = List(MixerColor.entries.size) { 0f },
    val toning: MonochromeToning = MonochromeToning(),
) {
    fun writeNative(values: FloatArray, start: Int) {
        values[start] = if (enabled) 1f else 0f
        values[start + 1] = film.ordinal.toFloat()
        values[start + 2] = filterHue
        values[start + 3] = filterStrength
        mix.forEachIndexed { index, value -> values[start + 4 + index] = value }
        floatArrayOf(toning.shadowHue, toning.shadowSaturation, toning.highlightHue, toning.highlightSaturation,
            toning.balance).copyInto(values, start + 12)
    }
}

internal const val monochromeWords = 17

internal fun readMonochrome(values: FloatArray, start: Int): Monochrome = Monochrome(
    enabled = values[start] != 0f,
    film = FilmResponse.entries[values[start + 1].toInt()],
    filterHue = values[start + 2],
    filterStrength = values[start + 3],
    mix = MixerColor.entries.map { values[start + 4 + it.ordinal] },
    toning = MonochromeToning(
        shadowHue = values[start + 12],
        shadowSaturation = values[start + 13],
        highlightHue = values[start + 14],
        highlightSaturation = values[start + 15],
        balance = values[start + 16],
    ),
)

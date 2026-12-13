package com.example.relojandroid.awtrix

import com.example.relojandroid.data.ExchangeResult
import com.example.relojandroid.data.WeatherResult
import com.example.relojandroid.engine.WeatherIcon
import com.example.relojandroid.engine.rgbPixels
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** JSON bodies for the AWTRIX 3 custom app API (`POST /api/custom?name=...`). */
object AwtrixPayloads {

    private const val PAGE_SECONDS = 3
    private const val KANJI_PAGE_SECONDS = 6
    private const val KANJI_RGB = 0xFF5555

    // The clock marks a value as stale if no update arrives within this time.
    private const val LIFETIME_SECONDS = 15 * 60

    private val hostPattern = Regex("""[A-Za-z0-9._-]+(:\d{1,5})?""")

    /** A bare host name or IP address, optionally with a port. */
    fun isValidHost(host: String): Boolean = hostPattern.matches(host)

    /** Two pages, buy (C) and sell (V). */
    fun exchange(rate: ExchangeResult): JsonArray = buildJsonArray {
        addJsonObject { ratePage("C", rate.buy, "#00FF00") }
        addJsonObject { ratePage("V", rate.sell, "#FFAA00") }
    }

    /**
     * Uses the clock's own animated icon when [clockIcons] has it, and otherwise draws the
     * app's static one.
     */
    fun weather(weather: WeatherResult, clockIcons: Set<String> = emptySet()): JsonObject = buildJsonObject {
        val icon = WeatherIcon.fromWeatherCode(weather.weatherCode, weather.isDay)
        val gif = gifName(icon, weather.weatherCode)?.takeIf { it in clockIcons }
        put("text", "${weather.temperature.toInt()}°C")
        put("color", "#FFFFFF")
        if (gif != null) {
            // The clock centers the text beside its icon on its own.
            put("icon", gif)
        } else {
            bitmap(width = 8, listOf(icon.rgbPixels()))
            // Keep the text to the right of the 8x8 icon.
            put("center", false)
            put("textOffset", 12)
        }
        put("noScroll", true)
        lifetime()
    }

    /** Name of the matching icon in the common AWTRIX weather set, if there is one. */
    private fun gifName(icon: WeatherIcon, weatherCode: Int): String? = when (icon) {
        WeatherIcon.CLEAR_DAY -> "w-sunny"
        WeatherIcon.CLEAR_NIGHT -> "w-clear-night"
        WeatherIcon.PARTLY_CLOUDY_DAY -> "w-partlycloudy"
        // The set has no partly cloudy night.
        WeatherIcon.PARTLY_CLOUDY_NIGHT -> null
        WeatherIcon.CLOUDY -> "w-cloudy"
        WeatherIcon.FOG -> "w-fog"
        WeatherIcon.RAIN -> if (weatherCode == 65 || weatherCode == 82) "w-pouring" else "w-rainy"
        WeatherIcon.SNOW -> "w-snowy"
        WeatherIcon.STORM -> "w-lightning-rainy"
    }

    /** Two pages: the kanji with its reading, then the kanji with its meaning. */
    fun kanji(card: KanjiCard): JsonArray = buildJsonArray {
        val kanji = glyphPixels(card.kanji, KANJI_RGB)
        addJsonObject {
            put("text", "")
            bitmap(width = 32, listOf(kanji) + card.reading.map { glyphPixels(it, 0xFFFFFF) })
            put("duration", KANJI_PAGE_SECONDS)
            lifetime()
        }
        addJsonObject {
            put("text", card.meaning)
            put("color", "#FFFF00")
            // The bitmap is drawn over the text, so long meanings scroll behind the kanji.
            bitmap(width = 8, listOf(kanji))
            put("center", false)
            put("textOffset", 9)
            put("repeat", 1)
            put("duration", KANJI_PAGE_SECONDS)
            lifetime()
        }
    }

    private fun glyphPixels(char: Char, rgb: Int): List<Int> =
        MISAKI_GLYPHS.getValue(char).chunked(2).flatMap { row ->
            val bits = row.toInt(16)
            (0 until 8).map { x -> if (bits and (0x80 shr x) != 0) rgb else 0 }
        }

    /** Draws 8x8 [glyphs] side by side from the top left corner, padded to [width]. */
    private fun JsonObjectBuilder.bitmap(width: Int, glyphs: List<List<Int>>) {
        val pixels = (0 until 8).flatMap { y ->
            val row = glyphs.flatMap { it.subList(y * 8, y * 8 + 8) }
            row + List(width - row.size) { 0 }
        }
        putJsonArray("draw") {
            addJsonObject {
                putJsonArray("db") {
                    add(0)
                    add(0)
                    add(width)
                    add(8)
                    add(buildJsonArray { pixels.forEach { add(it) } })
                }
            }
        }
    }

    private fun JsonObjectBuilder.ratePage(label: String, value: Double, color: String) {
        put("text", "$label${value.toInt()}")
        put("color", color)
        put("duration", PAGE_SECONDS)
        lifetime()
    }

    private fun JsonObjectBuilder.lifetime() {
        put("lifetime", LIFETIME_SECONDS)
        put("lifetimeMode", 1)
    }
}

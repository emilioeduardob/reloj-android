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

    fun weather(weather: WeatherResult): JsonObject = buildJsonObject {
        val icon = WeatherIcon.fromWeatherCode(weather.weatherCode, weather.isDay)
        put("text", "${weather.temperature.toInt()}°C")
        put("color", "#FFFFFF")
        putJsonArray("draw") {
            addJsonObject {
                putJsonArray("db") {
                    add(0)
                    add(0)
                    add(8)
                    add(8)
                    add(buildJsonArray { icon.rgbPixels().forEach { add(it) } })
                }
            }
        }
        // Keep the text to the right of the 8x8 icon.
        put("center", false)
        put("textOffset", 12)
        put("noScroll", true)
        lifetime()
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

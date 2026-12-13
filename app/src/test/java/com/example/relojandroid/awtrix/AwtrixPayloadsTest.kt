package com.example.relojandroid.awtrix

import com.example.relojandroid.data.ExchangeResult
import com.example.relojandroid.data.WeatherResult
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AwtrixPayloadsTest {

    @Test
    fun exchangeHasBuyAndSellPages() {
        val pages = AwtrixPayloads.exchange(ExchangeResult(buy = 6214.27, sell = 6401.52, source = "bcp"))

        assertEquals(
            listOf("C6214", "V6401"),
            pages.map { it.jsonObject.getValue("text").jsonPrimitive.content }
        )
    }

    @Test
    fun weatherDrawsAnEightByEightIconBesideTheTemperature() {
        val page = AwtrixPayloads.weather(
            WeatherResult(temperature = 33.3, weatherCode = 0, windSpeed = 1.0, isDay = true)
        )

        assertEquals("33°C", page.getValue("text").jsonPrimitive.content)
        val bitmap = page.getValue("draw").jsonArray[0].jsonObject.getValue("db").jsonArray
        val pixels = bitmap[4].jsonArray.map { it.jsonPrimitive.content.toInt() }
        assertEquals(64, pixels.size)
        // Top row of the sun: "...YY..."
        assertEquals(listOf(0, 0, 0, 0xFFFF00, 0xFFFF00, 0, 0, 0), pixels.take(8))
    }

    @Test
    fun hostMustBeABareHostWithOptionalPort() {
        assertTrue(AwtrixPayloads.isValidHost("192.168.50.94"))
        assertTrue(AwtrixPayloads.isValidHost("awtrix_2c2690.local:80"))
        assertFalse(AwtrixPayloads.isValidHost(""))
        assertFalse(AwtrixPayloads.isValidHost("http://192.168.50.94"))
        assertFalse(AwtrixPayloads.isValidHost("192.168.50.94/api"))
        assertFalse(AwtrixPayloads.isValidHost("user@host"))
    }
}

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
    fun weatherPrefersTheClocksAnimatedIcon() {
        val sunny = WeatherResult(temperature = 20.0, weatherCode = 0, windSpeed = 1.0, isDay = true)

        val page = AwtrixPayloads.weather(sunny, setOf("w-sunny"))

        assertEquals("w-sunny", page.getValue("icon").jsonPrimitive.content)
        assertFalse("draw" in page)
    }

    @Test
    fun kanjiHasAReadingPageAndAMeaningPage() {
        val pages = AwtrixPayloads.kanji(KanjiCard('一', "いち", "one"))

        val bitmap = pages[0].jsonObject.getValue("draw").jsonArray[0].jsonObject.getValue("db").jsonArray
        assertEquals(32 * 8, bitmap[4].jsonArray.size)
        assertEquals("one", pages[1].jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun everyKanjiCardFitsTheMatrixAndHasItsGlyphs() {
        KanjiCard.ALL.forEach { card ->
            assertTrue("${card.kanji}: reading too long", card.reading.length <= 3)
            AwtrixPayloads.kanji(card)
        }
    }

    @Test
    fun kanjiChangesDailyAndCycles() {
        val size = KanjiCard.ALL.size.toLong()

        assertEquals(KanjiCard.ALL[0], KanjiCard.forDay(0))
        assertEquals(KanjiCard.ALL[1], KanjiCard.forDay(size + 1))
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

package com.pixel.lockdock

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class RainForecastTest {
    private val day = LocalDate.of(2026, 12, 28)

    private fun rain(answer: String) = MapsMcp.rain(JSONObject(answer), day, 0)
    private fun failure(http: Int, body: String): MapsMcp.Failure =
        runCatching { MapsMcp.unwrap(http, body) }.exceptionOrNull() as MapsMcp.Failure

    @Test
    fun 晚上八點後改看明天() {
        assertEquals(day, RainForecast.targetDay(LocalDateTime.of(2026, 12, 28, 0, 0)))
        assertEquals(day, RainForecast.targetDay(LocalDateTime.of(2026, 12, 28, 19, 59)))
        assertEquals(day.plusDays(1), RainForecast.targetDay(LocalDateTime.of(2026, 12, 28, 20, 0)))
    }

    @Test
    fun 問某一天的天氣() {
        val q = MapsMcp.weatherQuestion("台中市西屯區", day)
        assertEquals("台中市西屯區", q.getJSONObject("location").getString("address"))
        assertEquals("""[2026,12,28]""", listOf("year", "month", "day").map { q.getJSONObject("date").getInt(it) }.toString().replace(" ", ""))
        assertEquals("WEATHER", q.getJSONArray("capabilities").getString(0))
        assertFalse(q.has("hour"))
    }

    @Test
    fun 讀出降雨機率和溫度() {
        val body = """"precipitation":{"probability":{"percent":70,"type":"RAIN"}},"weatherCondition":{"description":{"text":"短暫陣雨"}},"minTemperature":{"degrees":21.6},"maxTemperature":{"degrees":28}"""
        for (answer in listOf("{$body}", """{"weather":{$body}}""")) {
            val r = rain(answer)!!
            assertEquals(70, r.percent)
            assertEquals("短暫陣雨・22～28°C", r.more)
            assertEquals("Google Maps", r.source)
        }
    }

    @Test
    fun 標示Google給的來源() {
        val r = rain("""{"weather":{"precipitation":{"probability":{"percent":5}},"attribution":{"title":"Google Weather","url":"https://w.example"}}}""")!!
        assertEquals("Google Weather", r.source)
        assertEquals("https://w.example", r.link)
    }

    @Test
    fun 省略數字是零_沒說是不明() {
        assertEquals(0, rain("""{"precipitation":{"probability":{"type":"RAIN"}}}""")!!.percent)
        val sunny = rain("""{"weatherCondition":{"description":{"text":"晴"}}}""")!!
        assertNull(sunny.percent)
        assertEquals("晴", sunny.more)
        assertNull(rain("{}"))
    }

    @Test
    fun 日期的說法() {
        val r = Rain(day, 10, "", null, null, 0)
        assertEquals("今天", r.dayName(day))
        assertEquals("明天", r.dayName(day.minusDays(1)))
        assertEquals("12/28", r.dayName(day.plusDays(3)))
        assertEquals("", r.more)
    }

    @Test
    fun 三種包法都讀得到答案() {
        val inner = """{"a":1}"""
        val text = """{"result":{"content":[{"type":"text","text":"{\"a\":1}"}]}}"""
        assertEquals(1, MapsMcp.unwrap(200, text).getInt("a"))
        assertEquals(1, MapsMcp.unwrap(200, "event: message\ndata: $text\n\n").getInt("a"))
        assertEquals(1, MapsMcp.unwrap(200, """{"result":{"structuredContent":$inner}}""").getInt("a"))
    }

    @Test
    fun 失敗的原因說得清楚_暫時的才很快重試() {
        val wrongKey = failure(400, """{"error":{"message":"API key not valid. Please pass a valid API key."}}""")
        assertTrue(wrongKey.message!!.contains("金鑰不對"))
        assertFalse(wrongKey.passing)
        assertTrue(failure(429, "").message!!.contains("次數用完"))
        assertTrue(failure(403, "{}").message!!.contains("Maps Demo Key"))
        assertTrue(failure(503, "<html>").passing)
        assertEquals("Google 說：no such place", failure(200, """{"result":{"isError":true,"content":[{"text":"no such place"}]}}""").message)
    }
}

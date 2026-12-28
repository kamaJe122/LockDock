package com.pixel.lockdock

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** 某一天的天氣；Google 沒說的是 null */
data class Rain(
    val day: LocalDate,
    val percent: Int?,
    val sky: String,
    val low: Int?,
    val high: Int?,
    val at: Long,
    /** Google 要求標示的來源名稱和網址 */
    val source: String = "Google Maps",
    val link: String = "",
) {
    /** 例：「短暫陣雨・22～28°C」 */
    val more: String
        get() = listOfNotNull(sky.ifEmpty { null }, if (low != null && high != null) "$low～$high°C" else null).joinToString("・")

    fun dayName(today: LocalDate = LocalDate.now()) = when (day) {
        today -> "今天"
        today.plusDays(1) -> "明天"
        else -> "${day.monthValue}/${day.dayOfMonth}"
    }
}

/**
 * 降雨機率圓環的資料：用使用者自己的金鑰問 Google 地圖，答案留在手機裡，圓環只讀留下來的答案。
 * 免費金鑰一天 100 次，所以 2 小時才重查一次，而且小工具更新或螢幕亮起時才查。
 */
object RainForecast {
    const val KEY_PAGE = "https://mapsplatform.google.com/maps-demo-key/"

    /** 免費金鑰一天可以查幾次 */
    const val FREE_PER_DAY = 100

    private const val MINUTE = 60_000L
    private const val FRESH = 120 * MINUTE

    /** 太舊的天氣不顯示 */
    private const val STALE = 360 * MINUTE

    /** 從幾點開始改看明天 */
    private const val EVENING = 20

    private val news = MutableStateFlow(0)

    /** 每次有新的答案或設定就會變 */
    val changes = news.asStateFlow()

    fun place(context: Context): String = prefs(context).getString("place", "").orEmpty()
    fun key(context: Context): String = runCatching { keyFile(context).readText() }.getOrDefault("")
    fun isReady(context: Context) = key(context).isNotEmpty() && place(context).isNotEmpty()

    /** 上一次查不到的原因；沒問題 = 空的 */
    fun problem(context: Context): String = prefs(context).getString("problem", "").orEmpty()

    /** 換了地點或金鑰，舊的答案就不能用了 */
    fun setUp(context: Context, place: String, key: String) {
        val cleanKey = key.filterNot { it.isWhitespace() }
        val file = keyFile(context)
        if (cleanKey.isEmpty()) file.delete() else file.writeText(cleanKey)
        prefs(context).edit().putString("place", place.trim())
            .remove("answer").remove("problem").remove("tried").remove("wait").apply()
        tell(context)
    }

    /** 還能看的答案 */
    fun current(context: Context, now: Long = System.currentTimeMillis()): Rain? =
        read(prefs(context).getString("answer", null))?.takeIf { now - it.at in 0..STALE && it.day >= LocalDate.now() }

    /** 圓環上的字 */
    data class Ring(val percent: Int?, val center: String, val badge: String)

    fun ring(context: Context): Ring {
        if (!isReady(context)) return Ring(null, "☔", "設定")
        val rain = current(context) ?: return Ring(null, "—", "☔")
        return Ring(rain.percent, rain.percent?.let { "$it%" } ?: "—", "☔${rain.dayName()}")
    }

    /** 給螢幕報讀用 */
    fun spoken(context: Context): String {
        val rain = current(context) ?: return "降雨機率，點一下看說明"
        return "${rain.dayName()}降雨機率 ${rain.percent?.let { "$it%" } ?: "不明"}，資料來自 ${rain.source}"
    }

    /** 今天用這支手機查了幾次 */
    fun usage(context: Context) = "今天查了 ${askedToday(prefs(context))} 次（免費金鑰一天 $FREE_PER_DAY 次）"

    /** 晚上 8 點後改看明天 */
    internal fun targetDay(now: LocalDateTime): LocalDate =
        if (now.hour >= EVENING) now.toLocalDate().plusDays(1) else now.toLocalDate()

    private fun isDue(context: Context): Boolean {
        if (!isReady(context)) return false
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        // 剛剛才失敗：等一下再試
        if (now - prefs.getLong("tried", 0) in 0 until prefs.getLong("wait", 0)) return false
        val rain = current(context) ?: return true
        return rain.day != targetDay(LocalDateTime.now()) || now - rain.at > FRESH
    }

    /** 該查的時候在背景查，查完更新所有小工具。[done] 一定會呼叫一次 */
    fun refreshIfDue(context: Context, done: () -> Unit = {}) {
        val app = context.applicationContext
        if (!isDue(app)) return done()
        thread(name = "rain") {
            try {
                update(app)
            } finally {
                done()
            }
        }
    }

    /** 要在背景執行緒。[force] = 不管上次什麼時候查的 */
    @Synchronized
    fun update(context: Context, force: Boolean = false) {
        if (!isReady(context) || !force && !isDue(context)) return
        val prefs = prefs(context)
        val place = place(context)
        val day = targetDay(LocalDateTime.now())
        prefs.edit().putInt("count", askedToday(prefs) + 1).putLong("day", LocalDate.now().toEpochDay()).apply()
        val edit = prefs.edit()
        val now: Long
        try {
            val answer = MapsMcp.call(key(context), "lookup_weather", MapsMcp.weatherQuestion(place, day))
            now = System.currentTimeMillis()
            val rain = MapsMcp.rain(answer, day, now)
                ?: throw MapsMcp.Failure("Google 地圖沒有這個地方的天氣，請把地點寫清楚一點。")
            edit.putString("answer", write(rain)).remove("problem").remove("wait")
        } catch (e: MapsMcp.Failure) {
            edit.putString("problem", e.message).putLong("wait", if (e.passing) 5 * MINUTE else 60 * MINUTE)
        }
        // 查的時候換了地點：這個答案不是新地點的
        if (place != place(context)) return
        edit.putLong("tried", System.currentTimeMillis()).apply()
        tell(context)
    }

    private fun tell(context: Context) {
        news.update { it + 1 }
        LockDockRepository.notifyAllWidgetsChanged(context)
    }

    private fun write(rain: Rain) = JSONObject().put("day", rain.day.toString()).put("percent", rain.percent)
        .put("sky", rain.sky).put("low", rain.low).put("high", rain.high).put("at", rain.at)
        .put("source", rain.source).put("link", rain.link).toString()

    private fun read(text: String?): Rain? = runCatching {
        val o = JSONObject(text!!)
        fun int(name: String) = if (o.has(name)) o.getInt(name) else null
        Rain(LocalDate.parse(o.getString("day")), int("percent"), o.optString("sky"), int("low"), int("high"), o.getLong("at"),
            o.getString("source"), o.getString("link"))
    }.getOrNull()

    private fun askedToday(prefs: SharedPreferences) =
        if (prefs.getLong("day", 0) == LocalDate.now().toEpochDay()) prefs.getInt("count", 0) else 0

    private fun prefs(context: Context) = context.getSharedPreferences("rain_forecast", Context.MODE_PRIVATE)

    /** 不放進手機的雲端備份 */
    private fun keyFile(context: Context) = File(context.noBackupFilesDir, "google_maps_key")
}

/** Google 官方的地圖 MCP 伺服器（一次 POST 的 JSON-RPC）：怎麼問、怎麼讀答案 */
object MapsMcp {
    /** 只有測試會改 */
    internal var endpoint = "https://mapstools.googleapis.com/mcp"

    /** 可以直接給使用者看的失敗原因。[passing] = 過幾分鐘就可能好了 */
    class Failure(message: String, val passing: Boolean = false) : Exception(message)

    fun weatherQuestion(place: String, day: LocalDate): JSONObject = JSONObject()
        .put("location", JSONObject().put("address", place))
        .put("date", JSONObject().put("year", day.year).put("month", day.monthValue).put("day", day.dayOfMonth))
        .put("capabilities", JSONArray().put("WEATHER"))
        .put("languageCode", "zh-TW")

    /** 什麼都沒說 = null */
    fun rain(answer: JSONObject, day: LocalDate, at: Long): Rain? {
        val from = listOfNotNull(answer.optJSONObject("weather"), answer)
        fun part(name: String) = from.firstNotNullOfOrNull { it.optJSONObject(name) }
        fun degrees(name: String) = part(name)?.takeIf { it.has("degrees") }?.optDouble("degrees")?.roundToInt()

        // 0% 時 Google 可能省略數字，只留下種類
        val percent = part("precipitation")?.optJSONObject("probability")
            ?.takeIf { it.has("percent") || it.has("type") }?.optInt("percent")?.coerceIn(0, 100)
        val sky = part("weatherCondition")?.optJSONObject("description")?.optString("text").orEmpty()
        val source = part("attribution")
        val rain = Rain(
            day, percent, sky, degrees("minTemperature"), degrees("maxTemperature"), at,
            source?.optString("title").orEmpty().ifEmpty { "Google Maps" }, source?.optString("url").orEmpty(),
        )
        return rain.takeIf { percent != null || rain.more.isNotEmpty() }
    }

    internal fun unwrap(http: Int, body: String): JSONObject {
        // 也可能包成 event stream
        val text = body.trim().let { if (it.startsWith("{")) it else it.substringAfter("data:", "").trim() }
        try {
            val all = JSONObject(text)
            all.optJSONObject("error")?.let { throw failure(http, it.optString("message")) }
            val result = all.getJSONObject("result")
            val said = result.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
            if (result.optBoolean("isError")) throw failure(http, said)
            return result.optJSONObject("structuredContent") ?: JSONObject(said)
        } catch (e: JSONException) {
            throw failure(http, "")
        }
    }

    private fun failure(http: Int, said: String): Failure {
        val s = said.lowercase()
        return when {
            "api key not valid" in s || "api key expired" in s -> Failure("金鑰不對，請重新複製貼上一次。")
            http == 429 || "quota" in s || "resource_exhausted" in s || "rate limit" in s ->
                Failure("今天的免費次數用完了，明天會恢復。")
            http == 401 || http == 403 || "permission denied" in s || "has not been used" in s || "is disabled" in s ->
                Failure("這把金鑰不能用在 Google 地圖 MCP。請用 Maps Demo Key，或在 Google Cloud 啟用「Maps Grounding Lite API」。")
            http >= 500 -> Failure("Google 地圖暫時沒有回應，等一下會再試。", passing = true)
            else -> Failure("Google 說：" + said.ifEmpty { "HTTP $http" })
        }
    }

    /** 要在背景執行緒。小工具更新只有大約 10 秒，所以不能等太久。@throws Failure */
    fun call(key: String, tool: String, arguments: JSONObject): JSONObject {
        var conn: HttpURLConnection? = null
        try {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
                .put("params", JSONObject().put("name", tool).put("arguments", arguments)).toString().toByteArray()
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000
                readTimeout = 5_000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json, text/event-stream")
                setRequestProperty("X-Goog-Api-Key", key)
                setFixedLengthStreamingMode(body.size)
            }
            conn.outputStream.use { it.write(body) }
            val http = conn.responseCode
            val answer = (if (http < 400) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes().decodeToString() }.orEmpty()
            return unwrap(http, answer)
        } catch (e: IOException) {
            throw Failure("連不到 Google 地圖，等一下會再試。", passing = true)
        } catch (e: IllegalArgumentException) {
            throw Failure("金鑰裡有不能用的字，請重新複製貼上一次。")
        } finally {
            conn?.disconnect()
        }
    }
}

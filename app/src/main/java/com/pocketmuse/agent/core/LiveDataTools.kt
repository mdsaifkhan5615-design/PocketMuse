package com.pocketmuse.agent.core

import android.content.Context
import com.pocketmuse.agent.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 100% Free, ZERO-API-KEY live data tools:
 * - Instant Time / Date / Day (offline)
 * - Weather & Rain forecast (Open-Meteo API, UAE/GPS city, cached offline)
 * - Latest News headlines (Google News RSS, cached offline)
 */
class LiveDataTools(
    private val context: Context,
    private val prefs: AppPrefs
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    fun getCurrentTimeAndDate(mode: String = "both"): String {
        val now = Date()
        val timeStr = SimpleDateFormat("hh:mm a", Locale.US).format(now)
        val dateStr = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.US).format(now)
        return when (mode) {
            "time" -> "Abhi time $timeStr hai."
            "date" -> "Aaj $dateStr hai."
            else -> "Abhi $timeStr hain, aur aaj $dateStr hai."
        }
    }

    suspend fun getWeather(cityOverride: String = "", rainFocus: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val city = cityOverride.trim().ifBlank { prefs.userCity.ifBlank { "Dubai" } }
            try {
                val (lat, lon, resolvedName) = geocodeCity(city)
                    ?: Triple(25.2048, 55.2708, "Dubai") // Safe UAE default

                val url = "https://api.open-meteo.com/v1/forecast" +
                    "?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,relative_humidity_2m,precipitation,rain,weather_code,wind_speed_10m" +
                    "&daily=precipitation_probability_max,temperature_2m_max,temperature_2m_min" +
                    "&timezone=auto&forecast_days=1"

                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                    val body = resp.body?.string().orEmpty()
                    val root = JSONObject(body)
                    val cur = root.getJSONObject("current")
                    val temp = cur.optDouble("temperature_2m", 0.0).toInt()
                    val humidity = cur.optInt("relative_humidity_2m", 0)
                    val wind = cur.optDouble("wind_speed_10m", 0.0).toInt()
                    val rainNow = cur.optDouble("rain", cur.optDouble("precipitation", 0.0))
                    val code = cur.optInt("weather_code", 0)

                    val daily = root.optJSONObject("daily")
                    val rainChance = daily?.optJSONArray("precipitation_probability_max")?.optInt(0, 0) ?: 0
                    val maxT = daily?.optJSONArray("temperature_2m_max")?.optDouble(0, temp.toDouble())?.toInt() ?: temp
                    val minT = daily?.optJSONArray("temperature_2m_min")?.optDouble(0, temp.toDouble())?.toInt() ?: temp
                    val cond = describeWeatherCode(code)

                    val cacheObj = JSONObject()
                        .put("city", resolvedName)
                        .put("temp", temp)
                        .put("max", maxT)
                        .put("min", minT)
                        .put("cond", cond)
                        .put("rainChance", rainChance)
                        .put("rainNow", rainNow)
                        .put("wind", wind)
                        .put("humidity", humidity)
                        .put("ts", System.currentTimeMillis())
                    prefs.cachedWeatherJson = cacheObj.toString()

                    formatWeatherReply(resolvedName, temp, minT, maxT, cond, rainChance, rainNow, wind, humidity, rainFocus, cached = false)
                }
            } catch (_: Exception) {
                val cached = prefs.cachedWeatherJson
                if (cached.isNotBlank()) {
                    runCatching {
                        val c = JSONObject(cached)
                        val ageMin = ((System.currentTimeMillis() - c.optLong("ts")) / 60_000L).coerceAtLeast(1L)
                        formatWeatherReply(
                            c.optString("city", city),
                            c.optInt("temp"),
                            c.optInt("min"),
                            c.optInt("max"),
                            c.optString("cond"),
                            c.optInt("rainChance"),
                            c.optDouble("rainNow"),
                            c.optInt("wind"),
                            c.optInt("humidity"),
                            rainFocus,
                            cached = true,
                            ageMinutes = ageMin
                        )
                    }.getOrElse { "Internet off hai aur weather cache khali hai, sir." }
                } else {
                    "Internet available nahi hai — weather check karne ke liye connection ON karein."
                }
            }
        }

    suspend fun getTopNews(topic: String = ""): String = withContext(Dispatchers.IO) {
        val region = prefs.newsRegion.ifBlank { "AE" }
        val url = if (topic.isNotBlank()) {
            val q = URLEncoder.encode(topic.trim(), "UTF-8")
            "https://news.google.com/rss/search?q=$q&hl=en-$region&gl=$region&ceid=$region:en"
        } else {
            "https://news.google.com/rss?hl=en-$region&gl=$region&ceid=$region:en"
        }

        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 PocketMuse/2.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                val xml = resp.body?.string().orEmpty()
                val headlines = parseRssTitles(xml, maxItems = 4)
                if (headlines.isEmpty()) throw RuntimeException("No headlines parsed")
                val label = if (topic.isNotBlank()) "$topic ki taza khabrein" else "$region ki top news"
                val text = "$label:\n" + headlines.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("\n")
                prefs.cachedNewsText = text
                prefs.cachedNewsTimeMs = System.currentTimeMillis()
                text
            }
        } catch (_: Exception) {
            val cached = prefs.cachedNewsText
            if (cached.isNotBlank()) {
                val ageMin = ((System.currentTimeMillis() - prefs.cachedNewsTimeMs) / 60_000L).coerceAtLeast(1L)
                "Offline cache ($ageMin min purani):\n$cached"
            } else {
                "News laane ke liye internet zaroori hai, sir."
            }
        }
    }

    private fun geocodeCity(city: String): Triple<Double, Double, String>? = runCatching {
        val q = URLEncoder.encode(city, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=$q&count=1&language=en&format=json"
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
            if (arr.length() == 0) return null
            val first = arr.getJSONObject(0)
            Triple(first.getDouble("latitude"), first.getDouble("longitude"), first.optString("name", city))
        }
    }.getOrNull()

    private fun parseRssTitles(xml: String, maxItems: Int): List<String> {
        val items = mutableListOf<String>()
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))
        var inItem = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT && items.size < maxItems) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name.equals("item", ignoreCase = true)) inItem = true
                    else if (inItem && parser.name.equals("title", ignoreCase = true)) {
                        val raw = parser.nextText().trim()
                        val clean = raw.substringBeforeLast(" - ").trim()
                        if (clean.isNotEmpty()) items.add(clean)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.equals("item", ignoreCase = true)) inItem = false
                }
            }
            event = parser.next()
        }
        return items
    }

    private fun formatWeatherReply(
        city: String,
        temp: Int,
        minT: Int,
        maxT: Int,
        cond: String,
        rainChance: Int,
        rainNow: Double,
        wind: Int,
        humidity: Int,
        rainFocus: Boolean,
        cached: Boolean,
        ageMinutes: Long = 0L
    ): String {
        val cacheTag = if (cached) " (last saved $ageMinutes min ago)" else ""
        return if (rainFocus) {
            val rainMsg = when {
                rainNow > 0.0 -> "Haan Boss, $city mein abhi barish ho rahi hai (${rainNow} mm)."
                rainChance >= 50 -> "Haan, aaj $city mein barish ka strong chance hai ($rainChance%)."
                rainChance >= 20 -> "$city mein halka chance hai ($rainChance%)."
                else -> "Nahi sir, aaj $city mein barish ka chance sirf $rainChance% hai — mausam $cond hai."
            }
            "$rainMsg Temp $temp°C$cacheTag."
        } else {
            "$city ka mausam $cond hai$cacheTag — $temp°C (min $minT° / max $maxT°). Barish ka chance $rainChance%, wind $wind km/h, humidity $humidity%."
        }
    }

    private fun describeWeatherCode(code: Int): String = when (code) {
        0 -> "saaf (clear)"
        1, 2 -> "thora badal (partly cloudy)"
        3 -> "cloudy"
        45, 48 -> "dhund / fog"
        51, 53, 55, 56, 57 -> "boonda baandi (drizzle)"
        61, 63, 65, 66, 67 -> "barish (rain)"
        71, 73, 75, 77 -> "snow"
        80, 81, 82 -> "barish ki bauchar (showers)"
        95, 96, 99 -> "toofan / thunderstorm"
        else -> "normal"
    }

    /**
     * $0 Free Real-Time Web Search (DuckDuckGo Lite + Instant Answer + Wikipedia fallback).
     */
    suspend fun webSearch(query: String): String = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.isEmpty()) return@withContext "Search query khali thi, Boss."
        val enc = URLEncoder.encode(cleanQ, "UTF-8")

        // 1. DuckDuckGo Lite HTML (fast, zero API key, real-time web results)
        val ddgResults = runCatching {
            val req = Request.Builder()
                .url("https://lite.duckduckgo.com/lite/?q=$enc")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 16; HONOR 600) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList<String>()
                val html = resp.body?.string().orEmpty()
                parseDdgLiteSnippets(html, maxItems = 4)
            }
        }.getOrDefault(emptyList())

        if (ddgResults.isNotEmpty()) {
            return@withContext "Web results for \"$cleanQ\":\n" +
                ddgResults.mapIndexed { i, item -> "${i + 1}. $item" }.joinToString("\n")
        }

        // 2. DuckDuckGo Instant Answer JSON fallback
        val instant = runCatching {
            val req = Request.Builder()
                .url("https://api.duckduckgo.com/?q=$enc&format=json&no_html=1&skip_disambig=1")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                val obj = JSONObject(resp.body?.string().orEmpty())
                obj.optString("AbstractText").ifBlank { obj.optString("Answer") }.trim()
            }
        }.getOrDefault("")

        if (instant.isNotBlank()) {
            return@withContext "$cleanQ: ${instant.take(420)}"
        }

        // 3. Wikipedia REST summary fallback (great for general knowledge)
        val wiki = runCatching {
            val slug = URLEncoder.encode(cleanQ.replace(" ", "_"), "UTF-8")
            val req = Request.Builder()
                .url("https://en.wikipedia.org/api/rest_v1/page/summary/$slug")
                .header("User-Agent", "PocketMuse/4.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                JSONObject(resp.body?.string().orEmpty()).optString("extract").trim()
            }
        }.getOrDefault("")

        if (wiki.isNotBlank()) {
            return@withContext wiki.take(420)
        }

        "Internet par \"$cleanQ\" ke liye live result nahi mila — internet connection check karein."
    }

    /**
     * Fetches and extracts readable text from any public webpage ($0 free).
     */
    suspend fun fetchWebpage(rawUrl: String): String = withContext(Dispatchers.IO) {
        val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl.trim()
        else "https://${rawUrl.trim()}"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext "Website open nahi hui (HTTP ${resp.code})."
                val html = resp.body?.string().orEmpty().take(120_000)
                val title = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    .find(html)?.groupValues?.get(1)?.let { cleanHtmlText(it) }.orEmpty()
                val text = html
                    .replace(Regex("""<(script|style|noscript|svg)[^>]*>.*?</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
                    .let { cleanHtmlText(it) }
                    .take(1400)
                if (text.isBlank()) "Page khali mila ($url)."
                else if (title.isNotBlank()) "$title:\n$text"
                else text
            }
        }.getOrElse { "Website load error: ${it.message}" }
    }

    private fun parseDdgLiteSnippets(html: String, maxItems: Int): List<String> {
        val titles = Regex("""<a[^>]*class=['"]result-link['"][^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html)
            .map { cleanHtmlText(it.groupValues[1]) }
            .filter { it.isNotBlank() }
            .toList()
        val snippets = Regex("""<td[^>]*class=['"]result-snippet['"][^>]*>(.*?)</td>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html)
            .map { cleanHtmlText(it.groupValues[1]) }
            .toList()
        val out = mutableListOf<String>()
        for (i in 0 until minOf(maxItems, titles.size)) {
            val t = titles[i]
            val s = snippets.getOrNull(i).orEmpty()
            out.add(if (s.isNotBlank()) "$t — ${s.take(160)}" else t)
        }
        return out
    }

    private fun cleanHtmlText(raw: String): String = raw
        .replace(Regex("""<[^>]+>"""), " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
}

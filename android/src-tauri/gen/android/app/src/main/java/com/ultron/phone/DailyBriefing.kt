package com.ultron.phone

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates a single "Good Morning" daily briefing combining:
 * 1. Weather for configured city (default: Kochi)
 * 2. Today's pending reminders
 * 3. Daily earnings target vs today's expenses
 * 4. City traffic / top local news headlines
 *
 * Config persisted in SharedPreferences("ultron_briefing") (included in backups).
 */
object DailyBriefing {
    private const val TAG = "DailyBriefing"
    const val PREFS_NAME = "ultron_briefing"
    private const val KEY_CITY = "city"
    private const val KEY_EARNINGS_TARGET = "earnings_target"
    private const val KEY_INCLUDE_WEATHER = "include_weather"
    private const val KEY_INCLUDE_REMINDERS = "include_reminders"
    private const val KEY_INCLUDE_EARNINGS = "include_earnings"
    private const val KEY_INCLUDE_NEWS = "include_news"

    private val BRIEFING_RE = Regex(
        "^(?:(?:hey|ok|okay|ultron|friday|vision|jarvis)[\\s,.!?-]*)*" +
            "(?:good\\s+morning|suprabhatham|suprabhatam|daily\\s+brief(?:ing)?|morning\\s+brief(?:ing)?|innathe\\s+brief(?:ing)?|briefing|brief\\s+me|" +
            "ഗുഡ്\\s*മോർണിംഗ്|സുപ്രഭാതം|ബ്രീഫിംഗ്|ഇന്നത്തെ\\s*ബ്രീഫിംഗ്)" +
            "[\\s,.!?;:।]*$",
        RegexOption.IGNORE_CASE
    )

    fun isBriefingCommand(text: String): Boolean = BRIEFING_RE.matches(text.trim())

    fun getConfigJson(context: Context): JSONObject {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return JSONObject()
            .put("city", prefs.getString(KEY_CITY, "Kochi") ?: "Kochi")
            .put("earningsTarget", prefs.getInt(KEY_EARNINGS_TARGET, 1500))
            .put("includeWeather", prefs.getBoolean(KEY_INCLUDE_WEATHER, true))
            .put("includeReminders", prefs.getBoolean(KEY_INCLUDE_REMINDERS, true))
            .put("includeEarnings", prefs.getBoolean(KEY_INCLUDE_EARNINGS, true))
            .put("includeNews", prefs.getBoolean(KEY_INCLUDE_NEWS, true))
    }

    fun saveConfig(
        context: Context,
        city: String,
        earningsTarget: Int,
        includeWeather: Boolean,
        includeReminders: Boolean,
        includeEarnings: Boolean,
        includeNews: Boolean,
    ) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_CITY, city.trim().ifEmpty { "Kochi" }.take(60))
            .putInt(KEY_EARNINGS_TARGET, earningsTarget.coerceAtLeast(0))
            .putBoolean(KEY_INCLUDE_WEATHER, includeWeather)
            .putBoolean(KEY_INCLUDE_REMINDERS, includeReminders)
            .putBoolean(KEY_INCLUDE_EARNINGS, includeEarnings)
            .putBoolean(KEY_INCLUDE_NEWS, includeNews)
            .commit()
    }

    private fun fetchText(urlStr: String, timeoutMs: Int = 6_000): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) OpenUltron/1.0")
            }
            if (conn.responseCode !in 200..299) return ""
            conn.inputStream.bufferedReader().use { it.readText().take(200_000) }
        } catch (e: Exception) {
            Log.w(TAG, "fetchText failed ($urlStr): ${e.message}")
            ""
        } finally {
            conn?.disconnect()
        }
    }

    private fun weatherCodeText(code: Int): String = when (code) {
        0 -> "clear sky"
        1, 2 -> "partly cloudy"
        3 -> "cloudy"
        45, 48 -> "foggy"
        51, 53, 55 -> "light drizzle"
        61, 63 -> "rain"
        65 -> "heavy rain"
        80, 81, 82 -> "rain showers"
        95, 96, 99 -> "thunderstorm"
        else -> "mixed weather"
    }

    private fun fetchWeatherLine(city: String): String {
        // Default Kochi coords to stay fast & reliable even if geocoding times out.
        var lat = 9.9312
        var lon = 76.2673
        var label = city
        if (!city.equals("Kochi", ignoreCase = true)) {
            val geoRaw = fetchText("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&name=${Uri.encode(city)}")
            try {
                val first = JSONObject(geoRaw).optJSONArray("results")?.optJSONObject(0)
                if (first != null) {
                    lat = first.optDouble("latitude", lat)
                    lon = first.optDouble("longitude", lon)
                    label = first.optString("name", city)
                }
            } catch (_: Exception) {}
        }
        val raw = fetchText(
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,weather_code&daily=temperature_2m_max,precipitation_probability_max&timezone=auto&forecast_days=1"
        )
        return try {
            val j = JSONObject(raw)
            val cur = j.getJSONObject("current")
            val daily = j.getJSONObject("daily")
            val temp = Math.round(cur.optDouble("temperature_2m", 0.0))
            val sky = weatherCodeText(cur.optInt("weather_code", 0))
            val rainPct = daily.optJSONArray("precipitation_probability_max")?.optInt(0, 0) ?: 0
            "$label weather: $temp°C, $sky, rain chance $rainPct%."
        } catch (_: Exception) {
            "$label weather unavailable right now."
        }
    }

    private fun fetchNewsLine(city: String): String {
        val xml = fetchText(
            "https://news.google.com/rss/search?q=${Uri.encode("$city traffic OR $city news")}&hl=en-IN&gl=IN&ceid=IN:en"
        )
        if (xml.isEmpty()) return "$city traffic/news unavailable right now."
        val titles = xml.split("<item>").drop(1).take(2).mapNotNull { part ->
            val raw = Regex("<title>([\\s\\S]*?)</title>").find(part)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            raw.replace(Regex("<!\\[CDATA\\[|\\]\\]>"), "")
                .replace(Regex("<[^>]*>"), "")
                .replace("&#39;", "'").replace("&quot;", "\"").replace("&amp;", "&")
                .replace(Regex("\\s+-\\s+[^-]+$"), "")
                .trim()
                .takeIf { it.isNotEmpty() }
        }
        return if (titles.isEmpty()) "$city news: no top headlines right now."
        else "$city traffic & news: ${titles.joinToString("; ")}."
    }

    fun generate(context: Context): String {
        val cfg = getConfigJson(context)
        val city = cfg.optString("city", "Kochi").ifBlank { "Kochi" }
        val target = cfg.optInt("earningsTarget", 1500)
        val parts = mutableListOf<String>()

        val dayLabel = SimpleDateFormat("EEEE, MMM d", Locale.US).format(Date())
        parts.add("Good morning! Today is $dayLabel.")

        if (cfg.optBoolean("includeWeather", true)) {
            parts.add(fetchWeatherLine(city))
        }
        if (cfg.optBoolean("includeReminders", true)) {
            val remLine = LocalCommandRouter.todayRemindersSummary(context)
            parts.add(remLine)
        }
        if (cfg.optBoolean("includeEarnings", true)) {
            val todaySpent = ExpenseStore.totalForDate(context)
            val spentStr = ExpenseStore.formatAmount(todaySpent)
            if (target > 0) {
                val goalWithExp = ExpenseStore.formatAmount(target + todaySpent)
                parts.add("Daily earnings target: ₹$target (today's expenses ₹$spentStr; earn ₹$goalWithExp to stay ahead).")
            } else {
                parts.add("Today's expenses so far: ₹$spentStr.")
            }
        }
        if (cfg.optBoolean("includeNews", true)) {
            parts.add(fetchNewsLine(city))
        }

        val text = parts.joinToString(" ")
        LocalActivityLog.append(context, "daily_briefing", "city=$city target=$target ok=true")
        Log.i(TAG, "briefing generated len=${text.length}")
        return text
    }
}

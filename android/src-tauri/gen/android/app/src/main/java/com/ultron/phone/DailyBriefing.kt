package com.ultron.phone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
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

    private fun weatherCodeTextMl(code: Int): String = when (code) {
        0 -> "തെളിഞ്ഞ ആകാശം"
        1, 2 -> "ഭാഗികമായി മേഘാവൃതം"
        3 -> "മേഘാവൃതം"
        45, 48 -> "മൂടൽമഞ്ഞ്"
        51, 53, 55 -> "ചെറിയ ചാറ്റൽ മഴ"
        61, 63 -> "മഴ"
        65 -> "കനത്ത മഴ"
        80, 81, 82 -> "മഴത്തുള്ളികൾ"
        95, 96, 99 -> "ഇടിമിന്നലോട് കൂടിയ മഴ"
        else -> "മിക്സഡ് കാലാവസ്ഥ"
    }

    private fun dayNameMl(date: Date): String {
        val cal = java.util.Calendar.getInstance().apply { time = date }
        return when (cal.get(java.util.Calendar.DAY_OF_WEEK)) {
            java.util.Calendar.SUNDAY -> "ഞായറാഴ്ച"
            java.util.Calendar.MONDAY -> "തിങ്കളാഴ്ച"
            java.util.Calendar.TUESDAY -> "ചൊവ്വാഴ്ച"
            java.util.Calendar.WEDNESDAY -> "ബുധനാഴ്ച"
            java.util.Calendar.THURSDAY -> "വ്യാഴാഴ്ച"
            java.util.Calendar.FRIDAY -> "വെള്ളിയാഴ്ച"
            else -> "ശനിയാഴ്ച"
        }
    }

    private fun isOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchWeatherLine(city: String): String? {
        var lat = 9.9312
        var lon = 76.2673
        var label = if (city.equals("Kochi", ignoreCase = true)) "കൊച്ചി" else city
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
                "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
                "&daily=temperature_2m_min,temperature_2m_max,precipitation_probability_max,weather_code&timezone=auto&forecast_days=1"
        )
        if (raw.isEmpty()) return null
        return try {
            val j = JSONObject(raw)
            val cur = j.getJSONObject("current")
            val daily = j.getJSONObject("daily")
            val temp = Math.round(cur.optDouble("temperature_2m", 0.0))
            val feels = Math.round(cur.optDouble("apparent_temperature", temp.toDouble()))
            val humidity = Math.round(cur.optDouble("relative_humidity_2m", 0.0))
            val wind = Math.round(cur.optDouble("wind_speed_10m", 0.0))
            val sky = weatherCodeTextMl(cur.optInt("weather_code", 0))
            val minT = Math.round(daily.optJSONArray("temperature_2m_min")?.optDouble(0, temp.toDouble()) ?: temp.toDouble())
            val maxT = Math.round(daily.optJSONArray("temperature_2m_max")?.optDouble(0, temp.toDouble()) ?: temp.toDouble())
            val rainPct = daily.optJSONArray("precipitation_probability_max")?.optInt(0, 0) ?: 0
            val todaySky = weatherCodeTextMl(daily.optJSONArray("weather_code")?.optInt(0, 0) ?: 0)
            "$label കാലാവസ്ഥ: ഇപ്പോൾ $temp ഡിഗ്രി സെൽഷ്യസ്, $sky, ഫീൽ ചെയ്യുന്നത് $feels ഡിഗ്രി, ഹ്യുമിഡിറ്റി $humidity ശതമാനം, കാറ്റ് മണിക്കൂറിൽ $wind കിലോമീറ്റർ, മഴ സാധ്യത $rainPct ശതമാനം. ഇന്നത്തെ പ്രവചനം: $minT മുതൽ $maxT ഡിഗ്രി വരെ, $todaySky."
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchNewsLine(city: String): String? {
        val cityLabel = if (city.equals("Kochi", ignoreCase = true)) "കൊച്ചി" else city
        val mlXml = fetchText(
            "https://news.google.com/rss/search?q=${Uri.encode("$city traffic OR $city news")}&hl=ml&gl=IN&ceid=IN:ml"
        )
        val xml = if (mlXml.contains("<item>")) {
            mlXml
        } else {
            fetchText("https://news.google.com/rss/search?q=${Uri.encode("$city traffic OR $city news")}&hl=en-IN&gl=IN&ceid=IN:en")
        }
        if (xml.isEmpty()) return null
        val items = xml.split("<item>").drop(1).take(3).mapNotNull { part ->
            val raw = Regex("<title>([\\s\\S]*?)</title>").find(part)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            val title = raw.replace(Regex("<!\\[CDATA\\[|\\]\\]>"), "")
                .replace(Regex("<[^>]*>"), "")
                .replace("&#39;", "'").replace("&quot;", "\"").replace("&amp;", "&")
                .replace(Regex("\\s+-\\s+[^-]+$"), "")
                .trim()
            val src = Regex("<source[^>]*>([\\s\\S]*?)</source>").find(part)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            title.takeIf { it.isNotEmpty() }?.let { if (src.isNotEmpty()) "$it ($src)" else it }
        }
        return if (items.isEmpty()) null
        else "$cityLabel ട്രാഫിക് വാർത്തകളും പ്രധാന വിശേഷങ്ങളും: ${items.joinToString(". ")}."
    }

    fun generate(context: Context): String {
        val cfg = getConfigJson(context)
        val city = cfg.optString("city", "Kochi").ifBlank { "Kochi" }
        val target = cfg.optInt("earningsTarget", 1500)
        val online = isOnline(context)
        val now = Date()
        val parts = mutableListOf<String>()

        val dayLabel = "${dayNameMl(now)}, ${SimpleDateFormat("MMM d", Locale.US).format(now)}"
        parts.add("സുപ്രഭാതം! ഇന്ന് $dayLabel.")

        // When offline, silently skip weather and news and speak local data only.
        if (online && cfg.optBoolean("includeWeather", true)) {
            fetchWeatherLine(city)?.let { parts.add(it) }
        }
        if (cfg.optBoolean("includeReminders", true)) {
            val remLine = LocalCommandRouter.todayRemindersSummary(context)
            parts.add(
                if (remLine.startsWith("No reminders")) "ഇന്ന് റിമൈൻഡറുകൾ ഒന്നും സെറ്റ് ചെയ്തിട്ടില്ല."
                else "ഇന്നത്തെ റിമൈൻഡറുകൾ: ${remLine.removePrefix("Today's reminders").trim()}"
            )
        }
        if (cfg.optBoolean("includeEarnings", true)) {
            val todaySpent = ExpenseStore.totalForDate(context)
            val spentStr = ExpenseStore.formatAmount(todaySpent)
            if (target > 0) {
                val goalWithExp = ExpenseStore.formatAmount(target + todaySpent)
                parts.add("ഇന്നത്തെ വരുമാന ടാർഗെറ്റ് $target രൂപ. ഇന്നത്തെ ചിലവ് $spentStr രൂപ. ടാർഗെറ്റ് നേടാൻ ഇന്ന് $goalWithExp രൂപ സമ്പാദിക്കണം.")
            } else {
                parts.add("ഇന്നത്തെ ചിലവ് ഇതുവരെ $spentStr രൂപ.")
            }
        }
        if (online && cfg.optBoolean("includeNews", true)) {
            fetchNewsLine(city)?.let { parts.add(it) }
        }

        val text = parts.joinToString(" ")
        LocalActivityLog.append(context, "daily_briefing", "city=$city target=$target lang=ml offline=${!online} ok=true")
        ConversationContext.recordTurn(context, "good morning", text)
        Log.i(TAG, "Malayalam briefing generated len=${text.length} offline=${!online}")
        return text
    }
}

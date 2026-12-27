package com.ultron.phone

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single active countdown timer store + Malayalam/Manglish/English parser.
 * Persisted in SharedPreferences("ultron_timer") and rescheduled on boot/update.
 */
object TimerStore {
    private const val TAG = "TimerStore"
    private const val PREFS = "ultron_timer"
    private const val KEY_ACTIVE = "active_timer"
    private const val KEY_PENDING_REPLACE = "pending_replace"
    private const val PENDING_TTL_MS = 90_000L
    const val MODE_TIMER = "timer"
    private const val TIMER_ALARM_ID = 8901

    data class ActiveTimer(
        val id: Int,
        val endAtMs: Long,
        val durationSec: Long,
        val label: String,
        val createdAtMs: Long,
    )

    data class ParsedTimer(
        val durationSec: Long,
        val label: String,
    )

    private val TIMER_WORD_RE = Regex(
        "\\b(?:timer|timers|countdown)\\b|ടൈമർ|ടൈമറ",
        RegexOption.IGNORE_CASE
    )
    private val TIMER_CANCEL_RE = Regex(
        "\\b(?:cancel|stop|delete|remove|clear|off|nirthu|nirth|ozhivakk\\w*|venda\\w*)\\b|നിർത്ത്|നിർത്തൂ|നിർത്തുക|ക്യാൻസൽ|കാൻസൽ|ഒഴിവാക്ക|വേണ്ട|ഓഫ്",
        RegexOption.IGNORE_CASE
    )
    private val TIMER_QUERY_RE = Regex(
        "\\b(?:baakki|bakki|left|remain\\w*|ethra|status|time\\s*left|how\\s*long|how\\s*much)\\b|ബാക്കി|എത്ര|ശേഷി",
        RegexOption.IGNORE_CASE
    )

    private val NUM_MAP = mapOf(
        "a" to 1L, "an" to 1L, "one" to 1L, "two" to 2L, "three" to 3L, "four" to 4L, "five" to 5L,
        "six" to 6L, "seven" to 7L, "eight" to 8L, "nine" to 9L, "ten" to 10L, "fifteen" to 15L,
        "twenty" to 20L, "thirty" to 30L, "forty" to 40L, "fortyfive" to 45L, "fifty" to 50L, "sixty" to 60L,
        "oru" to 1L, "onnu" to 1L, "randu" to 2L, "moonnu" to 3L, "moonu" to 3L, "naalu" to 4L,
        "anju" to 5L, "aaru" to 6L, "ezhu" to 7L, "ettu" to 8L, "onpathu" to 9L, "pathu" to 10L,
        "pathinanchu" to 15L, "pathinanj" to 15L, "irupathu" to 20L, "muppathu" to 30L, "nalppathu" to 40L, "anpathu" to 50L,
        "ഒരു" to 1L, "ഒന്ന്" to 1L, "രണ്ട്" to 2L, "രണ്ടു" to 2L, "മൂന്ന്" to 3L, "മൂന്നു" to 3L,
        "നാല്" to 4L, "നാലു" to 4L, "അഞ്ച്" to 5L, "അഞ്ചു" to 5L, "ആറ്" to 6L, "ആറു" to 6L,
        "ഏഴ്" to 7L, "ഏഴു" to 7L, "എട്ട്" to 8L, "എട്ടു" to 8L, "ഒൻപത്" to 9L, "ഒമ്പത്" to 9L,
        "പത്ത്" to 10L, "പതിനഞ്ച്" to 15L, "പതിനഞ്ചു" to 15L, "ഇരുപത്" to 20L, "മുപ്പത്" to 30L, "നാൽപ്പത്" to 40L, "അൻപത്" to 50L, "അമ്പത്" to 50L,
    )

    private val NUM_TOK = (listOf("\\d{1,4}") + NUM_MAP.keys.sortedByDescending { it.length }.map { Regex.escape(it) }).joinToString("|")

    private val DURATION_RE = Regex(
        "(?:^|\\s)($NUM_TOK)\\s*-?\\s*(hours?|hrs?|hr|minutes?|mins?|min|seconds?|secs?|sec|മണിക്കൂർ|മണിക്കൂറ|മിനിറ്റ്|മിനിട്ട്|മിനിറ്റ|മിനി|സെക്കൻഡ്|സെക്കന്റ്|സെക്കൻഡ|സെക്ക)",
        RegexOption.IGNORE_CASE
    )

    private fun parseNum(tok: String): Long? =
        tok.trim().toLongOrNull() ?: NUM_MAP[tok.trim().lowercase(Locale.ROOT)]

    fun formatDurationMl(totalSec: Long): String {
        val s = totalSec.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        val parts = mutableListOf<String>()
        if (h > 0L) parts.add("$h മണിക്കൂർ")
        if (m > 0L) parts.add("$m മിനിറ്റ്")
        if (sec > 0L || parts.isEmpty()) parts.add("$sec സെക്കൻഡ്")
        return parts.joinToString(" ")
    }

    fun formatDurationEn(totalSec: Long): String {
        val s = totalSec.coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        val parts = mutableListOf<String>()
        if (h > 0L) parts.add("$h ${if (h == 1L) "hour" else "hours"}")
        if (m > 0L) parts.add("$m ${if (m == 1L) "minute" else "minutes"}")
        if (sec > 0L || parts.isEmpty()) parts.add("$sec ${if (sec == 1L) "second" else "seconds"}")
        return parts.joinToString(" ")
    }

    fun isTimerCancel(raw: String, matchText: String): Boolean =
        (TIMER_WORD_RE.containsMatchIn(raw) || TIMER_WORD_RE.containsMatchIn(matchText)) &&
            (TIMER_CANCEL_RE.containsMatchIn(raw) || TIMER_CANCEL_RE.containsMatchIn(matchText)) &&
            !DURATION_RE.containsMatchIn(raw)

    fun isTimerQuery(raw: String, matchText: String): Boolean =
        (TIMER_WORD_RE.containsMatchIn(raw) || TIMER_WORD_RE.containsMatchIn(matchText)) &&
            (TIMER_QUERY_RE.containsMatchIn(raw) || TIMER_QUERY_RE.containsMatchIn(matchText)) &&
            !DURATION_RE.containsMatchIn(raw) &&
            !TIMER_CANCEL_RE.containsMatchIn(raw)

    fun parseTimerSet(raw: String, matchText: String): ParsedTimer? {
        if (!TIMER_WORD_RE.containsMatchIn(raw) && !TIMER_WORD_RE.containsMatchIn(matchText)) return null
        val m = DURATION_RE.find(raw) ?: DURATION_RE.find(matchText) ?: return null
        val num = parseNum(m.groupValues[1]) ?: return null
        if (num <= 0L) return null
        val unit = m.groupValues[2].lowercase(Locale.ROOT)
        val mult = when {
            unit.startsWith("h") || unit.contains("മണിക്കൂർ") || unit.contains("മണിക്കൂറ") -> 3600L
            unit.startsWith("m") || unit.contains("മിനി") -> 60L
            else -> 1L
        }
        val totalSec = num * mult
        if (totalSec <= 0L || totalSec > 24L * 3600L) return null
        return ParsedTimer(durationSec = totalSec, label = "Timer")
    }

    fun getActive(context: Context): ActiveTimer? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ACTIVE, "") ?: ""
        if (raw.isBlank()) return null
        return try {
            val o = JSONObject(raw)
            val endAt = o.optLong("endAtMs", 0L)
            if (endAt <= System.currentTimeMillis() - 10_000L) {
                prefs.edit().remove(KEY_ACTIVE).commit()
                return null
            }
            ActiveTimer(
                id = o.optInt("id", TIMER_ALARM_ID),
                endAtMs = endAt,
                durationSec = o.optLong("durationSec", 0L),
                label = o.optString("label", "Timer").ifBlank { "Timer" },
                createdAtMs = o.optLong("createdAtMs", 0L),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun statusJson(context: Context): JSONObject {
        val t = getActive(context)
        if (t == null) {
            return JSONObject()
                .put("active", false)
                .put("id", 0)
                .put("endAtMs", 0L)
                .put("durationSec", 0L)
                .put("remainingSec", 0L)
                .put("label", "")
        }
        val rem = ((t.endAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        return JSONObject()
            .put("active", rem > 0L)
            .put("id", t.id)
            .put("endAtMs", t.endAtMs)
            .put("durationSec", t.durationSec)
            .put("remainingSec", rem)
            .put("label", t.label)
    }

    fun savePendingReplace(context: Context, durationSec: Long, label: String) {
        val o = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("durationSec", durationSec)
            .put("label", label)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PENDING_REPLACE, o.toString()).commit()
    }

    fun hasPendingReplace(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_REPLACE, "") ?: ""
        if (raw.isBlank()) return false
        return try {
            val o = JSONObject(raw)
            if (System.currentTimeMillis() - o.optLong("ts", 0L) > PENDING_TTL_MS) {
                prefs.edit().remove(KEY_PENDING_REPLACE).commit()
                false
            } else true
        } catch (_: Exception) {
            false
        }
    }

    fun consumePendingReplace(context: Context): ParsedTimer? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_REPLACE, "") ?: ""
        if (raw.isBlank()) return null
        prefs.edit().remove(KEY_PENDING_REPLACE).commit()
        return try {
            val o = JSONObject(raw)
            if (System.currentTimeMillis() - o.optLong("ts", 0L) > PENDING_TTL_MS) return null
            val dur = o.optLong("durationSec", 0L)
            if (dur <= 0L) return null
            ParsedTimer(dur, o.optString("label", "Timer"))
        } catch (_: Exception) {
            null
        }
    }

    fun clearPendingReplace(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_PENDING_REPLACE).commit()
    }

    private fun buildTriggerPi(context: Context, endAtMs: Long, label: String): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ReminderAlarmReceiver.ACTION_TRIGGER
            putExtra(ReminderAlarmReceiver.EXTRA_ID, TIMER_ALARM_ID)
            putExtra(ReminderAlarmReceiver.EXTRA_TASK, label)
            putExtra(ReminderAlarmReceiver.EXTRA_SPEECH, "ടൈമർ കഴിഞ്ഞു")
            putExtra(ReminderAlarmReceiver.EXTRA_MODE, MODE_TIMER)
            putExtra(ReminderAlarmReceiver.EXTRA_DAILY, false)
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, TIMER_ALARM_ID, intent, piFlags)
    }

    /**
     * Schedules the single exact timer and verifies it is persisted in SharedPreferences.
     * Returns (ActiveTimer?, errorReason).
     */
    fun schedule(context: Context, durationSec: Long, label: String = "Timer"): Pair<ActiveTimer?, String> {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return null to "alarm_service_unavailable"
        val now = System.currentTimeMillis()
        val endAtMs = now + durationSec * 1000L

        // Cancel any previous timer alarm cleanly.
        cancelAlarmOnly(appCtx)

        val pi = buildTriggerPi(appCtx, endAtMs, label)
        val scheduleErr = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val showIntent = Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val showFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val showPi = PendingIntent.getActivity(appCtx, TIMER_ALARM_ID + 1, showIntent, showFlags)
                am.setAlarmClock(AlarmManager.AlarmClockInfo(endAtMs, showPi), pi)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endAtMs, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, endAtMs, pi)
            }
            ""
        } catch (e: SecurityException) {
            "permission_denied"
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message ?: "schedule_failed"}"
        }
        if (scheduleErr.isNotEmpty()) return null to scheduleErr

        val obj = JSONObject()
            .put("id", TIMER_ALARM_ID)
            .put("endAtMs", endAtMs)
            .put("durationSec", durationSec)
            .put("label", label)
            .put("createdAtMs", now)
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE, obj.toString()).commit()

        // Verify persisted DB entry before returning success.
        val verified = getActive(appCtx)
        if (verified == null || verified.endAtMs != endAtMs) {
            return null to "db_verify_failed"
        }
        val clock = SimpleDateFormat("h:mm:ss a", Locale.US).format(Date(endAtMs))
        val log = "timer:scheduled id=$TIMER_ALARM_ID dur=${durationSec}s end=$clock verified=true"
        Log.i(TAG, log)
        ReminderDebugLog.append(appCtx, log)
        return verified to ""
    }

    private fun cancelAlarmOnly(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            val pi = buildTriggerPi(context, 0L, "Timer")
            am.cancel(pi)
        } catch (_: Exception) {}
    }

    fun cancel(context: Context): Boolean {
        val appCtx = context.applicationContext
        val had = getActive(appCtx) != null
        cancelAlarmOnly(appCtx)
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_ACTIVE).remove(KEY_PENDING_REPLACE).commit()
        TimerService.sendStop(appCtx)
        if (had) {
            ReminderDebugLog.append(appCtx, "timer:cancelled id=$TIMER_ALARM_ID")
            LocalActivityLog.append(appCtx, "timer_cancelled", "id=$TIMER_ALARM_ID")
        }
        return had
    }

    fun clearOnFire(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_ACTIVE).commit()
    }

    fun rescheduleIfActive(context: Context) {
        val t = getActive(context) ?: return
        val remSec = ((t.endAtMs - System.currentTimeMillis()) / 1000L)
        if (remSec <= 1L) {
            clearOnFire(context)
            return
        }
        schedule(context, remSec, t.label)
    }
}

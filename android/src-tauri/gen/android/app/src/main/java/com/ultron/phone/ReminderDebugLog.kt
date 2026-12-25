package com.ultron.phone

import android.app.AlarmManager
import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent ring buffer for reminder lifecycle diagnostics so the user can
 * inspect/screenshot exact step traces even after lock screen or process restart.
 */
object ReminderDebugLog {
    private const val TAG = "UltronReminder"
    private const val PREFS_NAME = "ultron_reminder_debug"
    private const val KEY_LINES = "lines"
    private const val MAX_LINES = 14
    private val lock = Any()

    fun append(context: Context, line: String) {
        Log.i(TAG, line)
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "$ts $line"
        synchronized(lock) {
            try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val existing = try {
                    JSONArray(prefs.getString(KEY_LINES, "[]") ?: "[]")
                } catch (_: Exception) {
                    JSONArray()
                }
                val list = mutableListOf<String>()
                for (i in 0 until existing.length()) {
                    val s = existing.optString(i, "")
                    if (s.isNotEmpty()) list.add(s)
                }
                list.add(entry)
                while (list.size > MAX_LINES) list.removeAt(0)
                val out = JSONArray()
                list.forEach { out.put(it) }
                prefs.edit().putString(KEY_LINES, out.toString()).commit()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist reminder debug line", e)
            }
        }
    }

    fun read(context: Context): String {
        synchronized(lock) {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val arr = JSONArray(prefs.getString(KEY_LINES, "[]") ?: "[]")
                buildString {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "")
                        if (s.isEmpty()) continue
                        if (isNotEmpty()) append('\n')
                        append(s)
                    }
                }
            } catch (_: Exception) {
                ""
            }
        }
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return try {
            am.canScheduleExactAlarms()
        } catch (_: Exception) {
            false
        }
    }
}

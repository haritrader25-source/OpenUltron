package com.ultron.phone

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent local phone Activity log (visible in the Activity tab even offline/standalone).
 * Stores structured entries for media intents (parsed_command, video_id, intent_result, error),
 * briefings, expenses, notifications, backups, and updates.
 */
object LocalActivityLog {
    private const val PREFS_NAME = "ultron_activity_log"
    private const val KEY_ITEMS = "items"
    private const val MAX_ITEMS = 60
    private val lock = Any()

    fun append(context: Context, tool: String, result: String) {
        val cleanTool = tool.trim().take(60)
        val cleanResult = result.trim().take(400)
        if (cleanTool.isEmpty()) return
        synchronized(lock) {
            try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val existing = try {
                    JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
                } catch (_: Exception) {
                    JSONArray()
                }
                val entry = JSONObject()
                    .put("ts", System.currentTimeMillis() / 1000L)
                    .put("tool", cleanTool)
                    .put("result", cleanResult)
                val out = JSONArray()
                out.put(entry)
                val limit = MAX_ITEMS - 1
                for (i in 0 until existing.length().coerceAtMost(limit)) {
                    out.put(existing.get(i))
                }
                prefs.edit().putString(KEY_ITEMS, out.toString()).commit()
            } catch (_: Exception) {}
        }
    }

    fun readJson(context: Context): String {
        synchronized(lock) {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ITEMS, "[]") ?: "[]"
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ITEMS)
                .commit()
        }
    }
}

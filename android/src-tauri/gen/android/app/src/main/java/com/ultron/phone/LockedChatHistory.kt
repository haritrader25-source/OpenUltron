package com.ultron.phone

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent deduplicated queue of assistant/user messages spoken while the phone
 * was locked, screen-off, or the app was closed/backgrounded (including fired reminders).
 *
 * Drained atomically by UltronPage via VoicePlugin.consumeLockedChat() so each entry
 * is inserted into Chat exactly once without duplicates.
 */
object LockedChatHistory {
    private const val TAG = "LockedChatHistory"
    private const val PREFS_NAME = "ultron_locked_chat"
    private const val KEY_ITEMS = "items"
    private const val MAX_ITEMS = 60
    private val lock = Any()

    fun append(context: Context, id: String, role: String, text: String, tsMs: Long = System.currentTimeMillis()) {
        val rawClean = text.trim()
        if (rawClean.isEmpty()) return
        val clean = if (role == "ultron") ManglishDisplay.toDisplayManglish(rawClean) else rawClean
        val timeLabel = SimpleDateFormat("h:mm a", Locale.US).format(Date(tsMs))
        synchronized(lock) {
            try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val existing = try {
                    JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
                } catch (_: Exception) {
                    JSONArray()
                }
                for (i in 0 until existing.length()) {
                    val obj = existing.optJSONObject(i) ?: continue
                    if (obj.optString("id") == id) return // dedupe
                }
                val list = mutableListOf<JSONObject>()
                for (i in 0 until existing.length()) {
                    existing.optJSONObject(i)?.let { list.add(it) }
                }
                list.add(JSONObject().apply {
                    put("id", id)
                    put("role", role)
                    put("text", clean)
                    put("ts", tsMs)
                    put("time", timeLabel)
                })
                while (list.size > MAX_ITEMS) list.removeAt(0)
                val out = JSONArray()
                list.forEach { out.put(it) }
                prefs.edit().putString(KEY_ITEMS, out.toString()).commit()
                Log.i(TAG, "queued locked chat id=$id role=$role len=${clean.length}")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to append locked chat item", e)
            }
        }
    }

    fun count(context: Context): Int {
        synchronized(lock) {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val arr = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
                arr.length()
            } catch (_: Exception) {
                0
            }
        }
    }

    fun drain(context: Context): JSONArray {
        synchronized(lock) {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val arr = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
                if (arr.length() > 0) {
                    prefs.edit().putString(KEY_ITEMS, "[]").commit()
                }
                arr
            } catch (_: Exception) {
                JSONArray()
            }
        }
    }
}

package com.ultron.phone

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Exports and imports all non-secret OpenUltron app state:
 * - Long-term memory (ultron_long_term_memory)
 * - Reminders (ultron_reminders) + reschedules future exact alarms on import
 * - Conversation context & current topic (ultron_conversation_ctx)
 * - Wake settings & calibrated threshold (ultron_wake)
 * - WebView localStorage snapshot supplied by the frontend
 *
 * API keys / vault secrets (ultron_vault) are intentionally excluded for safety.
 */
object AppBackup {
    private const val TAG = "AppBackup"
    const val FORMAT = "openultron-backup"
    const val SCHEMA = 1

    private val BACKUP_PREFS = listOf(
        "ultron_long_term_memory",
        "ultron_reminders",
        "ultron_conversation_ctx",
        "ultron_wake",
    )

    private fun dumpPrefs(context: Context, name: String): JSONObject {
        val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        val out = JSONObject()
        for ((k, v) in prefs.all) {
            if (v == null) continue
            val entry = when (v) {
                is String -> JSONObject().put("t", "s").put("v", v)
                is Boolean -> JSONObject().put("t", "b").put("v", v)
                is Int -> JSONObject().put("t", "i").put("v", v)
                is Long -> JSONObject().put("t", "l").put("v", v)
                is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                else -> continue
            }
            out.put(k, entry)
        }
        return out
    }

    private fun restorePrefs(context: Context, name: String, data: JSONObject): Int {
        val editor = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
        editor.clear()
        var count = 0
        val keys = data.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val entry = data.optJSONObject(k) ?: continue
            val t = entry.optString("t", "")
            when (t) {
                "s" -> {
                    editor.putString(k, entry.optString("v", ""))
                    count += 1
                }
                "b" -> {
                    editor.putBoolean(k, entry.optBoolean("v", false))
                    count += 1
                }
                "i" -> {
                    editor.putInt(k, entry.optInt("v", 0))
                    count += 1
                }
                "l" -> {
                    editor.putLong(k, entry.optLong("v", 0L))
                    count += 1
                }
                "f" -> {
                    editor.putFloat(k, entry.optDouble("v", 0.0).toFloat())
                    count += 1
                }
            }
        }
        editor.commit()
        return count
    }

    data class ExportResult(
        val saved: Boolean,
        val location: String,
        val filename: String,
        val json: String,
        val error: String = "",
    )

    fun exportToDownloads(context: Context, localStorageJson: String, appVersion: String, versionCode: Long): ExportResult {
        val ctx = context.applicationContext
        val localObj = try {
            if (localStorageJson.isBlank()) JSONObject() else JSONObject(localStorageJson)
        } catch (_: Exception) {
            JSONObject()
        }
        val nativeObj = JSONObject()
        for (name in BACKUP_PREFS) {
            nativeObj.put(name, dumpPrefs(ctx, name))
        }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val filename = "Ultron-backup-$day.json"
        val full = JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("appVersion", appVersion)
            .put("versionCode", versionCode)
            .put("exportedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
            .put("localStorage", localObj)
            .put("native", nativeObj)
            .toString(2)

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Could not create Downloads entry")
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(full.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("Could not open output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                Log.i(TAG, "Exported backup to Downloads/$filename (${full.length} bytes)")
                ExportResult(true, "Downloads/$filename", filename, full)
            } else {
                val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, filename)
                file.writeText(full, Charsets.UTF_8)
                Log.i(TAG, "Exported backup to ${file.absolutePath} (${full.length} bytes)")
                ExportResult(true, file.absolutePath, filename, full)
            }
        } catch (e: Exception) {
            val err = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "Failed writing backup file: $err")
            ExportResult(false, "", filename, full, err)
        }
    }

    data class ImportResult(
        val ok: Boolean,
        val summary: String,
        val localStorageJson: String,
        val error: String = "",
    )

    fun importFromJson(context: Context, rawJson: String): ImportResult {
        val ctx = context.applicationContext
        val obj = try {
            JSONObject(rawJson)
        } catch (e: Exception) {
            return ImportResult(false, "", "{}", "Invalid JSON: ${e.message ?: "parse error"}")
        }
        val fmt = obj.optString("format", "")
        if (fmt != FORMAT) {
            return ImportResult(false, "", "{}", "Not an OpenUltron backup file (format=\"$fmt\")")
        }
        val nativeObj = obj.optJSONObject("native") ?: JSONObject()
        val counts = mutableListOf<String>()
        for (name in BACKUP_PREFS) {
            val data = nativeObj.optJSONObject(name) ?: continue
            val n = restorePrefs(ctx, name, data)
            when (name) {
                "ultron_long_term_memory" -> counts.add("memory:$n")
                "ultron_reminders" -> counts.add("reminders:$n")
                "ultron_conversation_ctx" -> counts.add("chat:$n")
                "ultron_wake" -> counts.add("wake:$n")
            }
        }
        // Reload wake sensitivity / calibrated threshold live & reschedule future exact reminders.
        try {
            WakeWordService.loadSensitivity(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "loadSensitivity after restore failed: ${e.message}")
        }
        try {
            LocalCommandRouter.rescheduleAllPending(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "rescheduleAllPending after restore failed: ${e.message}")
        }
        val localObj = obj.optJSONObject("localStorage") ?: JSONObject()
        val summary = "Restored (${counts.joinToString(", ").ifEmpty { "settings" }})"
        Log.i(TAG, summary)
        return ImportResult(true, summary, localObj.toString())
    }
}

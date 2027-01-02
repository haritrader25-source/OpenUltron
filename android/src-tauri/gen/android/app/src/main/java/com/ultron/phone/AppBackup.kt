package com.ultron.phone

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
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
 * - Expenses (ultron_expenses)
 * - Daily Briefing settings (ultron_briefing)
 * - Notification Reader settings (ultron_notif_reader)
 * - WebView localStorage snapshot supplied by the frontend
 *
 * API keys / vault secrets (ultron_vault) and update password (ultron_update_cfg)
 * are intentionally excluded for safety.
 *
 * Supports user-chosen SAF backup folder (falling back to Downloads/) and
 * automatic daily + pre-update backups.
 */
object AppBackup {
    private const val TAG = "AppBackup"
    const val FORMAT = "openultron-backup"
    const val SCHEMA = 2

    private const val CFG_PREFS = "ultron_backup_cfg"
    private const val KEY_TREE_URI = "folder_tree_uri"
    private const val KEY_FOLDER_LABEL = "folder_label"
    private const val KEY_LAST_AUTO_DAY = "last_auto_day"
    private const val KEY_LAST_AUTO_LOC = "last_auto_location"
    private const val KEY_LAST_AUTO_AT = "last_auto_at"

    private val BACKUP_PREFS = listOf(
        "ultron_long_term_memory",
        "ultron_reminders",
        "ultron_conversation_ctx",
        "ultron_wake",
        "ultron_expenses",
        "ultron_debts",
        "ultron_briefing",
        "ultron_notif_reader",
    )

    fun saveFolderUri(context: Context, treeUri: Uri) {
        val label = try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            docId.substringAfter(':').ifEmpty { docId }
        } catch (_: Exception) {
            treeUri.lastPathSegment ?: "Selected folder"
        }
        context.applicationContext.getSharedPreferences(CFG_PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TREE_URI, treeUri.toString())
            .putString(KEY_FOLDER_LABEL, label)
            .commit()
        Log.i(TAG, "Backup folder set to: $label")
    }

    fun getStatusJson(context: Context): JSONObject {
        val p = context.applicationContext.getSharedPreferences(CFG_PREFS, Context.MODE_PRIVATE)
        val hasFolder = !p.getString(KEY_TREE_URI, null).isNullOrEmpty()
        return JSONObject()
            .put("folderLabel", p.getString(KEY_FOLDER_LABEL, "")?.takeIf { it.isNotEmpty() } ?: "Downloads (default)")
            .put("hasCustomFolder", hasFolder)
            .put("lastAutoDay", p.getString(KEY_LAST_AUTO_DAY, "") ?: "")
            .put("lastAutoLocation", p.getString(KEY_LAST_AUTO_LOC, "") ?: "")
            .put("lastAutoAt", p.getString(KEY_LAST_AUTO_AT, "") ?: "")
    }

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
            when (entry.optString("t", "")) {
                "s" -> { editor.putString(k, entry.optString("v", "")); count += 1 }
                "b" -> { editor.putBoolean(k, entry.optBoolean("v", false)); count += 1 }
                "i" -> { editor.putInt(k, entry.optInt("v", 0)); count += 1 }
                "l" -> { editor.putLong(k, entry.optLong("v", 0L)); count += 1 }
                "f" -> { editor.putFloat(k, entry.optDouble("v", 0.0).toFloat()); count += 1 }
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

    private fun getAppVersionPair(context: Context): Pair<String, Long> {
        return try {
            @Suppress("DEPRECATION")
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
            Pair(pi.versionName ?: "1.0.6", vc)
        } catch (_: Exception) {
            Pair("1.0.6", 0L)
        }
    }

    private fun writeToCustomTree(context: Context, treeUri: Uri, filename: String, content: String): String {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val docUri = DocumentsContract.createDocument(context.contentResolver, parentUri, "application/json", filename)
            ?: throw IllegalStateException("Could not create document in chosen folder")
        context.contentResolver.openOutputStream(docUri)?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        } ?: throw IllegalStateException("Could not open chosen backup folder stream")
        val label = context.getSharedPreferences(CFG_PREFS, Context.MODE_PRIVATE).getString(KEY_FOLDER_LABEL, "Backup folder") ?: "Backup folder"
        return "$label/$filename"
    }

    private fun writeToDownloads(context: Context, filename: String, content: String): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create Downloads entry")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("Could not open output stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "Downloads/$filename"
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, filename)
            file.writeText(content, Charsets.UTF_8)
            file.absolutePath
        }
    }

    private fun buildBackupJson(context: Context, localStorageJson: String, appVersion: String, versionCode: Long): String {
        val localObj = try {
            if (localStorageJson.isBlank()) JSONObject() else JSONObject(localStorageJson)
        } catch (_: Exception) {
            JSONObject()
        }
        val nativeObj = JSONObject()
        for (name in BACKUP_PREFS) {
            nativeObj.put(name, dumpPrefs(context, name))
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("schema", SCHEMA)
            .put("appVersion", appVersion)
            .put("versionCode", versionCode)
            .put("exportedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
            .put("localStorage", localObj)
            .put("native", nativeObj)
            .toString(2)
    }

    fun exportToDownloads(context: Context, localStorageJson: String, appVersion: String, versionCode: Long, prefix: String = "Ultron-backup"): ExportResult {
        val ctx = context.applicationContext
        val full = buildBackupJson(ctx, localStorageJson, appVersion, versionCode)
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val filename = "$prefix-$day.json"

        val treeStr = ctx.getSharedPreferences(CFG_PREFS, Context.MODE_PRIVATE).getString(KEY_TREE_URI, null)
        if (!treeStr.isNullOrEmpty()) {
            try {
                val loc = writeToCustomTree(ctx, Uri.parse(treeStr), filename, full)
                Log.i(TAG, "Exported backup to custom folder: $loc")
                LocalActivityLog.append(ctx, "backup_export", "loc=$loc bytes=${full.length}")
                return ExportResult(true, loc, filename, full)
            } catch (e: Exception) {
                Log.w(TAG, "Custom backup folder failed, falling back to Downloads: ${e.message}")
            }
        }

        return try {
            val loc = writeToDownloads(ctx, filename, full)
            Log.i(TAG, "Exported backup to $loc (${full.length} bytes)")
            LocalActivityLog.append(ctx, "backup_export", "loc=$loc bytes=${full.length}")
            ExportResult(true, loc, filename, full)
        } catch (e: Exception) {
            val err = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "Failed writing backup file: $err")
            ExportResult(false, "", filename, full, err)
        }
    }

    fun exportAutoBackup(context: Context, localStorageJson: String, reason: String = "daily"): ExportResult {
        val ctx = context.applicationContext
        val (ver, code) = getAppVersionPair(ctx)
        val safeReason = reason.replace(Regex("[^a-z0-9_-]"), "_")
        val res = exportToDownloads(ctx, localStorageJson, ver, code, prefix = "Ultron-auto-$safeReason")
        if (res.saved) {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
            ctx.getSharedPreferences(CFG_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAST_AUTO_DAY, day)
                .putString(KEY_LAST_AUTO_LOC, res.location)
                .putString(KEY_LAST_AUTO_AT, stamp)
                .commit()
        }
        return res
    }

    fun maybeRunDailyAutoBackup(context: Context, localStorageJson: String): ExportResult? {
        val ctx = context.applicationContext
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val lastDay = ctx.getSharedPreferences(CFG_PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_AUTO_DAY, "")
        if (lastDay == today) return null
        return exportAutoBackup(ctx, localStorageJson, reason = "daily")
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
                "ultron_expenses" -> counts.add("expenses:$n")
                "ultron_debts" -> counts.add("debts:$n")
                "ultron_briefing" -> counts.add("briefing:$n")
                "ultron_notif_reader" -> counts.add("notif:$n")
            }
        }
        try { WakeWordService.loadSensitivity(ctx) } catch (_: Exception) {}
        try { LocalCommandRouter.rescheduleAllPending(ctx) } catch (_: Exception) {}
        val localObj = obj.optJSONObject("localStorage") ?: JSONObject()
        val summary = "Restored (${counts.joinToString(", ").ifEmpty { "settings" }})"
        Log.i(TAG, summary)
        LocalActivityLog.append(ctx, "backup_import", summary)
        return ImportResult(true, summary, localObj.toString())
    }
}

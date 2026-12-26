package com.ultron.phone

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Private in-app updater talking ONLY to the user's Cloudflare Worker proxy:
 *   App --[UPDATE_PASSWORD]--> Worker --[GITHUB_TOKEN]--> Private GitHub Release APK
 *
 * - UPDATE_PASSWORD is encrypted with Android Keystore AES-GCM (never in repo, APK, or backups).
 * - Runs AppBackup.exportAutoBackup() automatically before installing.
 * - Streams APK with live progress into cacheDir/updates/ and installs via FileProvider.
 */
object UpdateManager {
    private const val TAG = "UpdateManager"
    private const val PREFS_NAME = "ultron_update_cfg"
    private const val KEY_URL = "worker_url"
    private const val KEY_PASS_IV = "pass_iv"
    private const val KEY_PASS_CT = "pass_ct"
    private const val KEYSTORE_ALIAS = "ultron_update_pass_key"

    @Volatile var state: String = "idle" // idle | backing_up | downloading | installing | needs_permission | error
    @Volatile var percent: Int = 0
    @Volatile var downloadedBytes: Long = 0L
    @Volatile var totalBytes: Long = 0L
    @Volatile var errorText: String = ""
    @Volatile var statusText: String = ""
    @Volatile var lastDownloadedPath: String = ""

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    private fun encryptPassword(context: Context, password: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ct = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PASS_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(KEY_PASS_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
            .commit()
    }

    private fun decryptPassword(context: Context): String {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val iv = prefs.getString(KEY_PASS_IV, null) ?: return ""
            val ct = prefs.getString(KEY_PASS_CT, null) ?: return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Failed decrypting update password: ${e.message}")
            ""
        }
    }

    fun getConfigJson(context: Context): JSONObject {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_URL, "")?.trim().orEmpty()
        val hasPass = !prefs.getString(KEY_PASS_CT, null).isNullOrEmpty()
        return JSONObject()
            .put("workerUrl", url)
            .put("hasPassword", hasPass)
            .put("canInstall", canInstallPackages(context))
    }

    private fun isPlaceholderUrl(url: String): Boolean {
        val low = url.lowercase()
        return low.contains("<name>") ||
            low.contains("ultron-updates.") ||
            low.contains("your-worker") ||
            low.contains("example.com") ||
            low.contains("placeholder")
    }

    fun saveConfig(context: Context, workerUrl: String, password: String): JSONObject {
        val cleanUrl = workerUrl.trim().trimEnd('/')
        if (cleanUrl.isNotEmpty() && !cleanUrl.startsWith("https://")) {
            return JSONObject().put("ok", false).put("error", "Worker URL https:// ഉപയോഗിച്ച് തുടങ്ങണം.")
        }
        if (cleanUrl.isNotEmpty() && isPlaceholderUrl(cleanUrl)) {
            return JSONObject().put("ok", false).put("error", "ഇത് placeholder URL ആണ്. നിന്റെ യഥാർത്ഥ Cloudflare Worker URL നൽകുക (ഉദാ: https://my-worker.abc.workers.dev).")
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_URL, cleanUrl)
            .commit()
        if (password.isNotBlank()) {
            encryptPassword(context, password.trim())
        }
        return JSONObject().put("ok", true)
    }

    fun getStatusJson(context: Context): JSONObject {
        return JSONObject()
            .put("state", state)
            .put("percent", percent)
            .put("downloadedBytes", downloadedBytes)
            .put("totalBytes", totalBytes)
            .put("error", errorText)
            .put("statusText", statusText)
            .put("canInstall", canInstallPackages(context))
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        }
    }

    private fun compareSemver(a: String, b: String): Int {
        val pa = a.removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size, 3)) {
            val da = pa.getOrElse(i) { 0 }
            val db = pb.getOrElse(i) { 0 }
            if (da != db) return if (da > db) 1 else -1
        }
        return 0
    }

    fun checkLatest(context: Context): JSONObject {
        val current = try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.7"
        } catch (_: Exception) {
            "1.0.7"
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val workerUrl = prefs.getString(KEY_URL, "")?.trim()?.trimEnd('/').orEmpty()
        val password = decryptPassword(context)
        if (workerUrl.isEmpty() || password.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("notConfigured", true)
                .put("currentVersion", current)
                .put("error", "ആദ്യം Settings-ൽ നിന്റെ യഥാർത്ഥ Cloudflare Worker URL-ഉം Update Password-ഉം നൽകി Save ചെയ്യുക.")
        }
        if (!workerUrl.startsWith("https://") || isPlaceholderUrl(workerUrl)) {
            return JSONObject()
                .put("ok", false)
                .put("notConfigured", true)
                .put("currentVersion", current)
                .put("error", "Worker URL തെറ്റാണ് അല്ലെങ്കിൽ placeholder ആണ്. നിന്റെ Cloudflare Worker URL (https://...) ശരിയായി നൽകുക.")
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$workerUrl/latest").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Authorization", "Bearer $password")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) {
                return JSONObject().put("ok", false).put("currentVersion", current)
                    .put("error", "Update password തെറ്റാണ് (HTTP 401). Worker secret UPDATE_PASSWORD-ഉം ആപ്പിലെ password-ഉം ഒന്നുതന്നെയാണോ എന്ന് പരിശോധിക്കുക.")
            }
            if (code == 404) {
                return JSONObject().put("ok", false).put("currentVersion", current)
                    .put("error", "Worker URL-ൽ /latest കണ്ടെത്താനായില്ല (HTTP 404). URL ശരിയാണോ എന്നും GitHub release-ൽ APK ഉണ്ടോ എന്നും പരിശോധിക്കുക.")
            }
            if (code !in 200..299) {
                val serverErr = try { JSONObject(body).optString("error", "") } catch (_: Exception) { "" }
                return JSONObject().put("ok", false).put("currentVersion", current)
                    .put("error", "അപ്ഡേറ്റ് സെർവർ പിശക് (HTTP $code)${if (serverErr.isNotBlank()) ": $serverErr" else ""}. Worker secret GITHUB_TOKEN പരിശോധിക്കുക.")
            }
            val j = JSONObject(body)
            val latest = j.optString("version", j.optString("versionName", "")).removePrefix("v").trim()
            val updateAvailable = latest.isNotEmpty() && compareSemver(latest, current) > 0
            JSONObject()
                .put("ok", true)
                .put("currentVersion", current)
                .put("latestVersion", latest.ifEmpty { current })
                .put("updateAvailable", updateAvailable)
                .put("changelog", j.optString("changelog", ""))
                .put("apkName", j.optString("apkName", "Ultron-$latest.apk"))
                .put("size", j.optLong("size", 0L))
                .put("assetId", j.optString("assetId", ""))
                .put("publishedAt", j.optString("publishedAt", ""))
        } catch (e: java.net.UnknownHostException) {
            JSONObject()
                .put("ok", false)
                .put("currentVersion", current)
                .put("error", "Worker URL കണ്ടെത്താനായില്ല. URL-ൽ അക്ഷരത്തെറ്റ് ഉണ്ടോ അല്ലെങ്കിൽ ഇന്റർനെറ്റ് ഓഫ് ആണോ എന്ന് പരിശോധിക്കുക (${e.message}).")
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put("currentVersion", current)
                .put("error", "അപ്ഡേറ്റ് പരിശോധിക്കാനായില്ല: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }

    fun startDownloadAndInstall(activity: Activity, assetId: String, apkName: String, expectedSize: Long, localStorageJson: String) {
        val ctx = activity.applicationContext
        if (state == "downloading" || state == "backing_up") return

        if (!canInstallPackages(activity)) {
            state = "needs_permission"
            statusText = "Allow 'Install unknown apps' permission, then tap Download & Install again."
            errorText = ""
            LocalActivityLog.append(ctx, "update_perm", "needs REQUEST_INSTALL_PACKAGES permission")
            return
        }

        val workerUrl = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_URL, "")?.trim().orEmpty()
        val password = decryptPassword(ctx)
        if (workerUrl.isEmpty() || password.isEmpty()) {
            state = "error"
            errorText = "Update server URL അല്ലെങ്കിൽ password നൽകിയിട്ടില്ല."
            return
        }

        Thread {
            // 1. Auto-backup BEFORE downloading/installing update.
            state = "backing_up"
            percent = 0
            errorText = ""
            statusText = "അപ്ഡേറ്റിന് മുൻപ് ബാക്കപ്പ് എടുക്കുന്നു..."
            try {
                val b = AppBackup.exportAutoBackup(ctx, localStorageJson, reason = "pre_update")
                statusText = if (b.saved) "ബാക്കപ്പ് സേവ് ചെയ്തു (${b.location}). ഡൗൺലോഡ് ചെയ്യുന്നു..." else "ബാക്കപ്പ് മുന്നറിയിപ്പ്: ${b.error}. ഡൗൺലോഡ് ചെയ്യുന്നു..."
                LocalActivityLog.append(ctx, "auto_backup", "reason=pre_update saved=${b.saved} loc=${b.location}")
            } catch (e: Exception) {
                Log.w(TAG, "Pre-update backup failed: ${e.message}")
            }

            // 2. Stream APK from private Worker /download endpoint.
            state = "downloading"
            downloadedBytes = 0L
            totalBytes = expectedSize
            val safeName = apkName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "Ultron-update.apk" }
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
            // Remove stale APKs to keep cache lean.
            dir.listFiles()?.forEach { if (it.name != safeName) it.delete() }
            val target = File(dir, safeName)

            var conn: HttpURLConnection? = null
            try {
                val qs = if (assetId.isNotBlank()) "?assetId=${Uri.encode(assetId)}" else ""
                conn = (URL("$workerUrl/download$qs").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 120_000
                    setRequestProperty("Authorization", "Bearer $password")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Download HTTP $code")
                }
                val contentLen = conn.contentLengthLong
                if (contentLen > 0) totalBytes = contentLen

                conn.inputStream.use { input ->
                    FileOutputStream(target).use { out ->
                        val buf = ByteArray(32 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            downloadedBytes = done
                            percent = if (totalBytes > 0) ((done * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                        }
                    }
                }
                lastDownloadedPath = target.absolutePath
                percent = 100
                state = "installing"
                statusText = "$safeName ഇൻസ്റ്റാളർ തുറക്കുന്നു..."
                LocalActivityLog.append(ctx, "update_download", "apk=$safeName bytes=${target.length()} ok=true")

                // 3. Install via FileProvider (same fixed keystore -> installs cleanly in place!).
                installApkFile(activity, target)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                state = "error"
                errorText = msg
                statusText = "അപ്ഡേറ്റ് ഡൗൺലോഡ് പരാജയപ്പെട്ടു: $msg"
                LocalActivityLog.append(ctx, "update_error", "apk=$safeName err=\"$msg\"")
                Log.e(TAG, "Update failed", e)
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    fun installApkFile(activity: Activity, file: File) {
        if (!canInstallPackages(activity)) {
            state = "needs_permission"
            statusText = "${file.name} ഇൻസ്റ്റാൾ ചെയ്യാൻ 'Install unknown apps' അനുമതി അനുവദിക്കൂ."
            return
        }
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            LocalActivityLog.append(activity, "update_install", "file=${file.name} intent_launched=true")
        } catch (e: Exception) {
            state = "error"
            errorText = e.message ?: e.javaClass.simpleName
            statusText = "ഇൻസ്റ്റാളർ തുറക്കാൻ കഴിഞ്ഞില്ല: $errorText"
            LocalActivityLog.append(activity, "update_install", "file=${file.name} err=\"$errorText\"")
        }
    }
}

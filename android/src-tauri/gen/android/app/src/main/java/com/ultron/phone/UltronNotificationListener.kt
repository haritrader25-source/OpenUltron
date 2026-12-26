package com.ultron.phone

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONObject

/**
 * Reads incoming WhatsApp / Call (and optional SMS/per-app) notifications aloud.
 * Privacy rules:
 * - Off until user grants Notification Access AND enables the toggle.
 * - Mute during active calls (AudioManager.MODE_IN_CALL / MODE_IN_COMMUNICATION).
 * - NEVER reads OTPs, verification codes, banking, UPI, or card notifications.
 *
 * Config stored in SharedPreferences("ultron_notif_reader") (included in backups).
 */
class UltronNotificationListener : NotificationListenerService() {
    companion object {
        private const val TAG = "NotifReader"
        const val PREFS_NAME = "ultron_notif_reader"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_WHATSAPP = "read_whatsapp"
        private const val KEY_CALLS = "read_calls"
        private const val KEY_SMS = "read_sms"
        private const val KEY_MUTE_CALL = "mute_during_call"
        private const val KEY_PER_APP = "per_app_json"

        private val SENSITIVE_PKG_RE = Regex(
            "(?:bank|upi|paisa|phonepe|paytm|gpay|bhim|cred|slice|jupiter|fi\\.money|hdfc|icici|sbi|axis|kotak|federal|canara|pnb|bob|unionbank|idfc|indusind|razorpay|mobikwik|freecharge|amazonpay|whatsapp.*pay)",
            RegexOption.IGNORE_CASE
        )
        private val SENSITIVE_TEXT_RE = Regex(
            "\\b(?:otp|one[-\\s]?time\\s+password|verification\\s+code|security\\s+code|auth(?:entication)?\\s+code|cvv|mpin|upi\\s*pin|debited|credited|txn|transaction|a/c|acct|account\\s*(?:no|number|ending|bal)|balance|card\\s+ending|ifsc|neft|imps|rtgs|upi|rs\\.?|inr)\\b|" +
                "₹|ഒ\\.?ടി\\.?പി|ബാങ്ക്|പിൻ|അക്കൗണ്ട്|ബാലൻസ്",
            RegexOption.IGNORE_CASE
        )
        private val CODE_DIGIT_RE = Regex("(?:code|pin|otp|is)[:\\s-]*\\d{4,8}\\b", RegexOption.IGNORE_CASE)
        private val CALL_PKG_RE = Regex("(?:dialer|telecom|incallui|phone|call)", RegexOption.IGNORE_CASE)
        private val SMS_PKG_RE = Regex("(?:messaging|mms|sms|messages)", RegexOption.IGNORE_CASE)

        private var lastKey = ""
        private var lastTs = 0L

        fun isPermissionGranted(context: Context): Boolean {
            return try {
                val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
                val expected = ComponentName(context, UltronNotificationListener::class.java).flattenToString()
                flat.contains(expected) || flat.contains("${context.packageName}/${UltronNotificationListener::class.java.name}")
            } catch (_: Exception) {
                false
            }
        }

        fun getConfigJson(context: Context): JSONObject {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val perAppRaw = prefs.getString(KEY_PER_APP, "{}") ?: "{}"
            val perApp = try { JSONObject(perAppRaw) } catch (_: Exception) { JSONObject() }
            return JSONObject()
                .put("permissionGranted", isPermissionGranted(context))
                .put("enabled", prefs.getBoolean(KEY_ENABLED, false))
                .put("readWhatsApp", prefs.getBoolean(KEY_WHATSAPP, true))
                .put("readCalls", prefs.getBoolean(KEY_CALLS, true))
                .put("readSms", prefs.getBoolean(KEY_SMS, false))
                .put("muteDuringCall", prefs.getBoolean(KEY_MUTE_CALL, true))
                .put("perApp", perApp)
        }

        fun saveConfig(
            context: Context,
            enabled: Boolean,
            readWhatsApp: Boolean,
            readCalls: Boolean,
            readSms: Boolean,
            muteDuringCall: Boolean,
            perAppJson: String = "",
        ) {
            val edit = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putBoolean(KEY_WHATSAPP, readWhatsApp)
                .putBoolean(KEY_CALLS, readCalls)
                .putBoolean(KEY_SMS, readSms)
                .putBoolean(KEY_MUTE_CALL, muteDuringCall)
            if (perAppJson.isNotBlank()) {
                try {
                    edit.putString(KEY_PER_APP, JSONObject(perAppJson).toString())
                } catch (_: Exception) {}
            }
            edit.commit()
            Log.i(TAG, "notif_reader:config enabled=$enabled wa=$readWhatsApp calls=$readCalls sms=$readSms muteCall=$muteDuringCall")
        }

        fun isSensitive(pkg: String, title: String, text: String): Boolean {
            if (SENSITIVE_PKG_RE.containsMatchIn(pkg)) return true
            val combined = "$title $text"
            return SENSITIVE_TEXT_RE.containsMatchIn(combined) || CODE_DIGIT_RE.containsMatchIn(combined)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, false)) return

        // Mute during active phone/VoIP call.
        if (prefs.getBoolean(KEY_MUTE_CALL, true)) {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val mode = am?.mode ?: AudioManager.MODE_NORMAL
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE) {
                if (mode != AudioManager.MODE_RINGTONE) {
                    Log.d(TAG, "notif:skip reason=in_call pkg=$pkg")
                    return
                }
            }
        }

        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        // Strict privacy block for OTP / banking / UPI / cards.
        if (isSensitive(pkg, title, text)) {
            Log.i(TAG, "notif:privacy_blocked pkg=$pkg")
            LocalActivityLog.append(this, "notif_blocked", "pkg=$pkg reason=otp_or_banking")
            return
        }

        // Check per-app override first, then category defaults.
        val perApp = try { JSONObject(prefs.getString(KEY_PER_APP, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        val isWhatsApp = pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b"
        val isCall = notif.category == Notification.CATEGORY_CALL || CALL_PKG_RE.containsMatchIn(pkg)
        val isSms = SMS_PKG_RE.containsMatchIn(pkg)

        val allowed = if (perApp.has(pkg)) {
            perApp.optBoolean(pkg, false)
        } else when {
            isWhatsApp -> prefs.getBoolean(KEY_WHATSAPP, true)
            isCall -> prefs.getBoolean(KEY_CALLS, true)
            isSms -> prefs.getBoolean(KEY_SMS, false)
            else -> false
        }
        if (!allowed) return

        // Ignore ongoing summary notifications ("3 messages from 2 chats").
        if (sbn.isOngoing && !isCall) return
        if (Regex("^\\d+\\s+new\\s+messages?$", RegexOption.IGNORE_CASE).matches(text)) return

        val dedupKey = "$pkg|$title|$text"
        val now = System.currentTimeMillis()
        if (dedupKey == lastKey && now - lastTs < 15_000L) return
        lastKey = dedupKey
        lastTs = now

        val shortText = text.take(140)
        val spoken = when {
            isCall -> {
                val who = title.ifEmpty { "അജ്ഞാതൻ" }
                "$who ആണ് വിളിക്കുന്നത്."
            }
            isWhatsApp -> {
                val who = title.ifEmpty { "ആരോ" }
                if (shortText.isNotEmpty()) "$who-ന്റെ WhatsApp മെസ്സേജ്: $shortText"
                else "$who-ന്റെ WhatsApp മെസ്സേജ് വന്നു."
            }
            else -> {
                val who = title.ifEmpty { pkg.substringAfterLast('.') }
                if (shortText.isNotEmpty()) "$who: $shortText" else "$who നോട്ടിഫിക്കേഷൻ."
            }
        }

        Log.i(TAG, "notif:read pkg=$pkg who=\"$title\" len=${shortText.length}")
        LocalActivityLog.append(this, "notif_read", "pkg=$pkg who=\"$title\"")
        WakeWordService.speakExternalAnnouncement(this, spoken)
    }
}

package com.ultron.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.Normalizer

/**
 * Foreground microphone service holding the persistent "Ultron listening" notification,
 * shared wake word matching logic (mirroring frontend/src/lib/wakeWord.ts unchanged),
 * live debug status for the HUD, and immediate wake vibrate + beep feedback.
 *
 * The single SpeechRecognizer instance itself is owned by VoicePlugin (created and
 * started on the main thread with the Activity context) so wake word and the mic button
 * share the exact same recognizer setup and never run two recognizers at once.
 */
class WakeWordService : Service() {
    companion object {
        private const val TAG = "WakeWordService"
        private const val CHANNEL_ID = "ultron_wake_word_channel"
        private const val NOTIFICATION_ID = 4102

        private const val ACTION_START = "com.ultron.phone.WAKE_START"
        private const val ACTION_STOP = "com.ultron.phone.WAKE_STOP"
        private const val ACTION_UPDATE = "com.ultron.phone.WAKE_UPDATE"
        private const val EXTRA_LANG = "lang"
        private const val EXTRA_TEXT = "text"

        // Mirror of frontend/src/lib/wakeWord.ts (Malayalam stems + fuzzy Latin variants).
        private const val WAKE_STEM_PATTERN =
            "\\b(?:ul\\s+tron|(?:ultra|ultron|ultran|altron)[a-z]*)|ultron|ultran|altron|അൾട്ര|ആൾട്ര|അൽട്ര|ആൽട്ര|ട്രോൺ|ട്രോണ"
        private val WAKE_TOKEN_RE = Regex(
            "[^\\s,.!?;:…—–।-]*(?:$WAKE_STEM_PATTERN)[^\\s,.!?;:…—–।-]*[\\s,.!?;:…—–।-]*",
            RegexOption.IGNORE_CASE
        )

        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var toneGenerator: ToneGenerator? = null

        @Volatile var enabled: Boolean = false
        @Volatile var running: Boolean = false
        @Volatile var paused: Boolean = false
        @Volatile var status: String = "off"
        @Volatile var debugState: String = "Off"
        @Volatile var rmsDb: Float = 0f
        @Volatile var rmsCount: Int = 0
        @Volatile var entryCount: Int = 0
        @Volatile var startCalledCount: Int = 0
        @Volatile var onMainThread: Boolean = true
        @Volatile var readyFired: Boolean = false
        @Volatile var speechFired: Boolean = false
        @Volatile var blockedReason: String = ""
        @Volatile var partialText: String = ""
        @Volatile var restartCount: Int = 0
        @Volatile var lastHeard: String = ""
        @Volatile var lastError: String = ""
        @Volatile var langMode: String = "ml-IN"
        @Volatile var preferredLang: String = "ml-IN"
        @Volatile var wakeSeq: Long = 0L
        @Volatile var wakeText: String = ""

        @Volatile private var instance: WakeWordService? = null

        fun normalizeWakeText(text: String): String {
            return Normalizer.normalize(text, Normalizer.Form.NFC)
                .replace("\u0d23\u0d4d\u200d", "\u0d7a") // legacy ണ്‍ -> ൺ
                .replace("\u0d32\u0d4d\u200d", "\u0d7d") // legacy ല്‍ -> ൽ
                .replace("\u0d33\u0d4d\u200d", "\u0d7e") // legacy ള്‍ -> ൾ
                .replace(Regex("[\\u200c\\u200d]"), "")
        }

        fun isWakeWord(text: String): Boolean {
            return WAKE_TOKEN_RE.containsMatchIn(normalizeWakeText(text))
        }

        fun start(context: Context, lang: String = "ml-IN") {
            preferredLang = if (lang.isBlank() || lang == "auto") "ml-IN" else lang
            enabled = true
            paused = false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "Cannot start WakeWordService: RECORD_AUDIO not granted")
                status = "no_permission"
                debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
                lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
                return
            }
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LANG, preferredLang)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start WakeWordService", e)
                status = "error"
                debugState = "Service error: ${e.message ?: e.javaClass.simpleName}"
                lastError = e.message ?: e.javaClass.simpleName
            }
        }

        fun stop(context: Context) {
            enabled = false
            paused = false
            running = false
            status = "off"
            debugState = "Off"
            partialText = ""
            rmsDb = 0f
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.stopService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "stopService failed", e)
            }
        }

        fun updateNotificationText(context: Context, text: String) {
            val svc = instance
            if (svc != null) {
                svc.updateNotification(text)
                return
            }
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (running) {
                    nm?.notify(NOTIFICATION_ID, buildStaticNotification(context, text))
                }
            } catch (_: Exception) {}
        }

        fun vibrateAndBeep(context: Context) {
            vibrateNow(context)
            playBeepNow()
        }

        private fun vibrateNow(context: Context) {
            try {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                if (vibrator?.hasVibrator() == true) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vibrator.vibrate(VibrationEffect.createOneShot(120L, VibrationEffect.DEFAULT_AMPLITUDE))
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(120L)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "vibrateNow failed", e)
            }
        }

        private fun playBeepNow() {
            try {
                toneGenerator?.release()
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
                toneGenerator = tg
                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 160)
                mainHandler.postDelayed({
                    if (toneGenerator === tg) {
                        try { tg.release() } catch (_: Exception) {}
                        toneGenerator = null
                    }
                }, 260L)
            } catch (e: Exception) {
                Log.w(TAG, "playBeepNow failed", e)
            }
        }

        private fun buildStaticNotification(context: Context, text: String): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(context, 0, openIntent, piFlags)
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Ultron listening")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingIntent)
                .build()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                stopForegroundCompat()
                running = false
                status = "off"
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val text = intent?.getStringExtra(EXTRA_TEXT)
                if (!text.isNullOrBlank()) updateNotification(text)
                return START_STICKY
            }
            else -> {
                val lang = intent?.getStringExtra(EXTRA_LANG)
                if (!lang.isNullOrBlank() && lang != "auto") preferredLang = lang
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Log.w(TAG, "onStartCommand without RECORD_AUDIO; stopping")
                    status = "no_permission"
                    debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
                    lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
                    running = false
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!startForegroundCompat(debugState.ifBlank { "Starting..." })) {
                    running = false
                    status = "error"
                    stopSelf()
                    return START_NOT_STICKY
                }
                running = true
                return START_STICKY
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ultron listening",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Ultron listening for the wake word"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(text: String): Boolean {
        return try {
            val notification = buildStaticNotification(this, text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            lastError = e.message ?: e.javaClass.simpleName
            debugState = "Foreground error: $lastError"
            false
        }
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIFICATION_ID, buildStaticNotification(this, text))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update notification", e)
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed", e)
        }
    }

    override fun onDestroy() {
        try { toneGenerator?.release() } catch (_: Exception) {}
        toneGenerator = null
        if (instance === this) instance = null
        running = false
        super.onDestroy()
    }
}

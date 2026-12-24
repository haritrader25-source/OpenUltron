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
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.Normalizer

/**
 * Foreground microphone service that continuously listens for the wake word.
 *
 * Uses the exact same substring wake word matching logic as frontend/src/lib/wakeWord.ts
 * (unchanged). Checks both onPartialResults and onResults, restarts the recognizer
 * 300ms after any result or error, alternates away from forced ml-IN when needed,
 * and vibrates + beeps immediately upon wake detection.
 */
class WakeWordService : Service() {
    companion object {
        private const val TAG = "WakeWordService"
        private const val CHANNEL_ID = "ultron_wake_word_channel"
        private const val NOTIFICATION_ID = 4102
        private const val RESTART_DELAY_MS = 300L
        private const val MAX_ERRORS_BEFORE_LANG_TOGGLE = 3

        private const val ACTION_START = "com.ultron.phone.WAKE_START"
        private const val ACTION_STOP = "com.ultron.phone.WAKE_STOP"
        private const val ACTION_PAUSE = "com.ultron.phone.WAKE_PAUSE"
        private const val ACTION_RESUME = "com.ultron.phone.WAKE_RESUME"
        private const val EXTRA_LANG = "lang"

        // Mirror of frontend/src/lib/wakeWord.ts — do not change matching logic.
        private const val WAKE_STEM_PATTERN = "ultron|ultran|altron|അൾട്ര|ആൾട്ര|അൽട്ര|ആൽട്ര|ട്രോൺ|ട്രോണ"
        private val WAKE_TOKEN_RE = Regex(
            "[^\\s,.!?;:…—–।-]*(?:$WAKE_STEM_PATTERN)[^\\s,.!?;:…—–।-]*[\\s,.!?;:…—–।-]*",
            RegexOption.IGNORE_CASE
        )

        @Volatile var enabled: Boolean = false
        @Volatile var running: Boolean = false
        @Volatile var paused: Boolean = false
        @Volatile var status: String = "off"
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
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "Cannot start WakeWordService: RECORD_AUDIO not granted")
                status = "no_permission"
                lastError = "RECORD_AUDIO permission missing"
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
                lastError = e.message ?: e.javaClass.simpleName
            }
        }

        fun stop(context: Context) {
            enabled = false
            paused = false
            instance?.stopListeningInternal()
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.stopService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "stopService failed", e)
            }
            running = false
            status = "off"
        }

        fun pause() {
            paused = true
            val svc = instance
            if (svc != null) {
                svc.mainHandler.post {
                    svc.pauseInternal()
                }
            } else if (running) {
                status = "paused"
            }
        }

        fun resume(context: Context) {
            if (!enabled) return
            paused = false
            val svc = instance
            if (svc != null) {
                svc.mainHandler.post {
                    svc.resumeInternal()
                }
            } else {
                start(context, preferredLang)
            }
        }

        private fun errorName(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
            SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
            SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
            SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
            SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
            SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE"
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "ERROR_CANNOT_CHECK_SUPPORT"
            else -> "ERROR_UNKNOWN"
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var restartRunnable: Runnable? = null
    private var wakeTriggeredForSession = false
    private var useForcedLanguage = true
    private var consecutiveErrorsInMode = 0
    private var toneGenerator: ToneGenerator? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                enabled = false
                stopListeningInternal()
                stopForegroundCompat()
                running = false
                status = "off"
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseInternal()
                return START_STICKY
            }
            ACTION_RESUME -> {
                if (enabled) resumeInternal()
                return START_STICKY
            }
            else -> {
                val lang = intent?.getStringExtra(EXTRA_LANG)
                if (!lang.isNullOrBlank() && lang != "auto") preferredLang = lang
                enabled = true
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Log.w(TAG, "onStartCommand without RECORD_AUDIO; stopping")
                    status = "no_permission"
                    lastError = "RECORD_AUDIO permission missing"
                    running = false
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!startForegroundCompat("Listening...")) {
                    running = false
                    status = "error"
                    stopSelf()
                    return START_NOT_STICKY
                }
                running = true
                if (!paused) {
                    startListeningInternal()
                } else {
                    status = "paused"
                    updateNotification("Paused")
                }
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

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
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

    private fun startForegroundCompat(text: String): Boolean {
        return try {
            val notification = buildNotification(text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
            false
        }
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIFICATION_ID, buildNotification(text))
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

    private fun cancelRestart() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.cancel()
        } catch (_: Exception) {}
        try {
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    private fun stopListeningInternal() {
        cancelRestart()
        destroyRecognizer()
    }

    private fun pauseInternal() {
        paused = true
        stopListeningInternal()
        if (running) {
            status = "paused"
            updateNotification("Paused")
        }
        Log.i(TAG, "WakeWordService paused")
    }

    private fun resumeInternal() {
        if (!enabled || !running) return
        paused = false
        wakeTriggeredForSession = false
        Log.i(TAG, "WakeWordService resumed")
        scheduleRestart(RESTART_DELAY_MS)
    }

    private fun scheduleRestart(delayMs: Long = RESTART_DELAY_MS) {
        cancelRestart()
        if (!enabled || !running || paused) return
        status = "restarting"
        restartCount += 1
        val count = restartCount
        Log.i(TAG, "Scheduling wake recognizer restart #$count in ${delayMs}ms (useForcedLanguage=$useForcedLanguage)")
        val r = Runnable {
            restartRunnable = null
            if (enabled && running && !paused) {
                startListeningInternal()
            }
        }
        restartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun startListeningInternal() {
        if (!enabled || !running || paused) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO revoked; pausing wake listener")
            status = "no_permission"
            lastError = "RECORD_AUDIO permission missing"
            updateNotification("Mic permission needed")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.e(TAG, "SpeechRecognizer unavailable on this device")
            status = "error"
            lastError = "Speech recognizer unavailable"
            scheduleRestart(RESTART_DELAY_MS)
            return
        }

        destroyRecognizer()
        wakeTriggeredForSession = false
        val activeLang = if (useForcedLanguage) preferredLang else null
        langMode = activeLang ?: "default"

        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (e: Exception) {
            Log.e(TAG, "createSpeechRecognizer failed", e)
            lastError = e.message ?: e.javaClass.simpleName
            scheduleRestart(RESTART_DELAY_MS)
            return
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (recognizer !== sr || paused) return
                status = "listening"
                val note = if (lastHeard.isNotBlank()) "Listening... \"$lastHeard\"" else "Listening..."
                updateNotification(note)
                Log.i(TAG, "onReadyForSpeech (langMode=$langMode, restart #$restartCount)")
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (recognizer !== sr || paused || wakeTriggeredForSession) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    ?: ""
                if (text.isEmpty()) return
                lastHeard = text
                lastError = ""
                Log.i(TAG, "onPartialResults (langMode=$langMode): $text")
                updateNotification("Heard: $text")
                if (isWakeWord(text)) {
                    onWakeDetected(text)
                }
            }

            override fun onResults(results: Bundle?) {
                if (recognizer !== sr || paused || wakeTriggeredForSession) return
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    ?: ""
                if (text.isNotEmpty()) {
                    consecutiveErrorsInMode = 0
                    lastHeard = text
                    lastError = ""
                    Log.i(TAG, "onResults (langMode=$langMode): $text")
                    updateNotification("Heard: $text")
                    if (isWakeWord(text)) {
                        onWakeDetected(text)
                        return
                    }
                }
                destroyRecognizer()
                scheduleRestart(RESTART_DELAY_MS)
            }

            override fun onError(error: Int) {
                if (recognizer !== sr || paused || wakeTriggeredForSession) return
                val name = errorName(error)
                lastError = "$name ($error)"
                Log.w(TAG, "onError $name ($error) langMode=$langMode consecutive=$consecutiveErrorsInMode")

                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    status = "no_permission"
                    updateNotification("Mic permission needed")
                    destroyRecognizer()
                    return
                }

                if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                ) {
                    if (useForcedLanguage) {
                        Log.w(TAG, "Forced language $preferredLang failed ($name); switching to default language")
                        useForcedLanguage = false
                        consecutiveErrorsInMode = 0
                    }
                } else {
                    consecutiveErrorsInMode++
                    if (consecutiveErrorsInMode >= MAX_ERRORS_BEFORE_LANG_TOGGLE) {
                        useForcedLanguage = !useForcedLanguage
                        consecutiveErrorsInMode = 0
                        Log.i(
                            TAG,
                            "Toggling forced language after repeated errors -> useForcedLanguage=$useForcedLanguage"
                        )
                    }
                }

                destroyRecognizer()
                scheduleRestart(RESTART_DELAY_MS)
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            if (activeLang != null) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLang)
            }
        }
        status = "listening"
        Log.i(TAG, "startListening (langMode=$langMode, restart #$restartCount, partial=true)")
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening threw exception", e)
            lastError = e.message ?: e.javaClass.simpleName
            destroyRecognizer()
            scheduleRestart(RESTART_DELAY_MS)
        }
    }

    private fun onWakeDetected(text: String) {
        if (wakeTriggeredForSession) return
        wakeTriggeredForSession = true
        Log.i(TAG, "WAKE WORD DETECTED: \"$text\" (langMode=$langMode)")

        // Immediate tactile + audible confirmation BEFORE anything else.
        vibrateNow()
        playBeepNow()

        // Release mic immediately so command listening / TTS can run cleanly.
        paused = true
        status = "paused"
        cancelRestart()
        destroyRecognizer()

        wakeText = text
        wakeSeq += 1L
        updateNotification("Heard wake word")
    }

    private fun vibrateNow() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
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

    override fun onDestroy() {
        stopListeningInternal()
        try { toneGenerator?.release() } catch (_: Exception) {}
        toneGenerator = null
        if (instance === this) instance = null
        running = false
        if (!enabled) status = "off"
        super.onDestroy()
    }
}

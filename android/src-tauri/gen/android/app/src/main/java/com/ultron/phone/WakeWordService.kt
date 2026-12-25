package com.ultron.phone

import android.Manifest
import android.app.KeyguardManager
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
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskListener
import org.vosk.android.SpeechService
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Foreground microphone service running offline Vosk wake word detection with a
 * partial WakeLock and persistent low-priority "Ultron listening" notification.
 *
 * - Survives app swipe-from-recents (START_STICKY + stopWithTask="false" + persisted prefs).
 * - When wake word fires while locked, screen off, or backgrounded: handles the full turn
 *   headlessly WITHOUT launching MainActivity (beep -> Google SpeechRecognizer -> Gemini -> TTS -> resume Vosk).
 * - When wake word fires while unlocked in the foreground: notifies the HUD via wakeSeq/wakeText.
 */
class WakeWordService : Service() {
    companion object {
        private const val TAG = "WakeWordService"
        private const val CHANNEL_ID = "ultron_wake_word_channel"
        private const val NOTIFICATION_ID = 4102

        private const val PREFS_NAME = "ultron_wake"
        private const val PREF_ENABLED = "wake_enabled"
        private const val PREF_LANG = "preferred_lang"

        private const val VAULT_PREFS = "ultron_vault"
        private const val VAULT_ALIAS = "com.ultron.phone.vault"
        private const val VAULT_IV = "iv"
        private const val VAULT_CT = "ct"

        private const val ACTION_START = "com.ultron.phone.WAKE_START"
        private const val ACTION_STOP = "com.ultron.phone.WAKE_STOP"
        private const val ACTION_PAUSE = "com.ultron.phone.WAKE_PAUSE"
        private const val ACTION_RESUME = "com.ultron.phone.WAKE_RESUME"
        private const val ACTION_UPDATE = "com.ultron.phone.WAKE_UPDATE"
        private const val EXTRA_LANG = "lang"
        private const val EXTRA_TEXT = "text"

        private const val VOSK_SAMPLE_RATE = 16000.0f
        private const val VOSK_MODEL_NAME = "vosk-model-small-en-us-0.15"
        private const val VOSK_MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        private const val VOSK_RESTART_MS = 1_000L
        private const val COMMAND_START_DELAY_MS = 250L
        private const val TTS_SAFETY_TIMEOUT_MS = 30_000L

        /**
         * Single editable list of whole-utterance wake words and Vosk phonetic aliases.
         * Matched as WHOLE UTTERANCES ONLY (never as substrings) after lowercasing and
         * stripping punctuation/apostrophes. Never add single common words (on, gone, how, our, have, done).
         * Keep in sync with ALIASES in frontend/src/lib/wakeWord.ts.
         */
        val ALIASES: List<String> = listOf(
            // Primary wake words
            "friday",
            "hey friday",
            "vision",
            "hey vision",
            // Jarvis + requested and predicted Vosk small-en variants
            "jarvis",
            "hey jarvis",
            "jar vis",
            "char vis",
            "hey jar vis",
            "hey char vis",
            "jar viz",
            "char viz",
            "jar this",
            "jar miss",
            "jar bus",
            "jar his",
            "jar is",
            "jar vish",
            "char vish",
            "jarv is",
            "jarves",
            "jervis",
            "hey jervis",
            "gervis",
            "darvis",
            "tarvis",
            "jar vice",
            "char vice",
            "jar face",
            "jar base",
            "jar fish",
            // Existing Ultron aliases (requested)
            "all gone",
            "are done",
            "our gun",
            "are gun",
            "how gone",
            "i've done",
            "have done",
            "al gone",
            "old ron",
            "ultra on",
            "ultra one",
            "all tron",
            "ul tron",
            "altron",
            "oltron",
            "argon",
            "our drone",
            "how drone",
            "all drone",
            "our trunk",
            "how trunk",
            "our chrome",
            "how chrome",
            "our prone",
            "al prone",
            // Existing Ultron aliases (additional plausible UL-tron variants)
            "al drone",
            "al trunk",
            "al chrome",
            "al drawn",
            "all drawn",
            "our drawn",
            "all trunk",
            "all chrome",
            "all prone",
            "are drone",
            "are trunk",
            "are chrome",
            "are prone",
            "old drone",
            "all ron",
            "our ron",
            "alt ron",
            "el tron",
            "eltron",
            "alltron",
            "iltron",
            "ultron one",
            "ultra run",
            "altron one",
            "al gun",
            "al tron",
            "ol tron",
            "our gone",
            "our group",
            "how gun",
            "how prone"
        )

        val GRAMMAR_PHRASES: List<String> = ALIASES + listOf("[unk]")

        // Match Malayalam stems anywhere (handles attached suffixes) and primary Latin wake variants.
        private const val WAKE_STEM_PATTERN =
            "\\b(?:ul\\s+tron|(?:ultra|ultron|ultran|altron)[a-z]*)|ultron|ultran|altron|അൾട്ര|ആൾട്ര|അൽട്ര|ആൽട്ര|ട്രോൺ|ട്രോണ"
        private val WAKE_TOKEN_RE = Regex(
            "[^\\s,.!?;:…—–।-]*(?:$WAKE_STEM_PATTERN)[^\\s,.!?;:…—–।-]*[\\s,.!?;:…—–।-]*",
            RegexOption.IGNORE_CASE
        )
        private val MEANINGFUL_TEXT_RE = Regex("[a-z0-9\\u0900-\\u097f\\u0d00-\\u0d7f]", RegexOption.IGNORE_CASE)
        private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
        private val MANGLISH_WORDS = Regex(
            "\\b(aanu|ennu|cheyyu|njan|entha|engane|illa|undu|venam|parayu)\\b",
            RegexOption.IGNORE_CASE
        )
        private val MALAYALAM_LOCALE = Locale("ml", "IN")

        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile private var toneGenerator: ToneGenerator? = null

        @Volatile var enabled: Boolean = false
        @Volatile var running: Boolean = false
        @Volatile var paused: Boolean = false
        @Volatile var appInForeground: Boolean = false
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
        @Volatile var langMode: String = "vosk (grammar:ON)"
        @Volatile var preferredLang: String = "ml-IN"
        @Volatile var screenAtWake: String = "n/a"
        @Volatile var lastWakeAlias: String = ""
        @Volatile var lastCompare: String = ""
        @Volatile var grammarEnabled: Boolean = false
        @Volatile var wakeCount: Int = 0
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

        /** Normalizes text for strict whole-utterance comparison: lowercase, trim, remove punctuation/apostrophes. */
        fun normalizeAliasKey(text: String): String {
            return normalizeWakeText(text)
                .lowercase(Locale.ROOT)
                .replace(Regex("['’`´]"), "")
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        private val ALIAS_MAP: Map<String, String> = ALIASES.associateBy { normalizeAliasKey(it) }

        fun hasOurGroupAlias(): Boolean = "our group" in ALIAS_MAP

        /** Returns matched alias/token label (e.g. "our group" or "Ultron"), or null if no wake match. */
        fun matchWakeAlias(text: String): String? {
            val normalized = normalizeWakeText(text)
            val aliasKey = normalizeAliasKey(normalized)
            if (aliasKey.isNotEmpty()) {
                val exact = ALIAS_MAP[aliasKey]
                if (exact != null) return exact
            }
            val match = WAKE_TOKEN_RE.find(normalized)
            if (match != null) return match.value.trim().trimEnd(',', '.', '!', '?', ';', ':', '…', '—', '–', '।', '-')
            return null
        }

        fun isWakeWord(text: String): Boolean {
            return matchWakeAlias(text) != null
        }

        fun stripWakeWord(text: String): String? {
            val normalized = normalizeWakeText(text)
            val aliasKey = normalizeAliasKey(normalized)
            if (aliasKey.isNotEmpty() && aliasKey in ALIAS_MAP) return ""
            val match = WAKE_TOKEN_RE.find(normalized) ?: return null
            val rest = (normalized.substring(0, match.range.first) + normalized.substring(match.range.last + 1))
                .replace(Regex("^[\\s,.!?;:…—–।-]+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            return if (MEANINGFUL_TEXT_RE.containsMatchIn(rest)) rest else ""
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }

        fun isWakeEnabledInPrefs(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_ENABLED, false)
        }

        fun start(context: Context, lang: String = "ml-IN") {
            val cleanLang = if (lang.isBlank() || lang == "auto") "ml-IN" else lang
            preferredLang = cleanLang
            enabled = true
            paused = false
            blockedReason = ""
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_ENABLED, true)
                .putString(PREF_LANG, cleanLang)
                .apply()

            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "Cannot start WakeWordService: RECORD_AUDIO not granted")
                status = "no_permission"
                blockedReason = "RECORD_AUDIO denied"
                debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
                lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
                return
            }

            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LANG, cleanLang)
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
                blockedReason = "service start failed: ${e.message ?: e.javaClass.simpleName}"
                debugState = "Service error: ${e.message ?: e.javaClass.simpleName}"
                lastError = e.message ?: e.javaClass.simpleName
            }
        }

        fun stop(context: Context) {
            enabled = false
            paused = false
            blockedReason = ""
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_ENABLED, false)
                .apply()
            val svc = instance
            if (svc != null) {
                svc.shutdownAndStop()
                return
            }
            running = false
            status = "off"
            debugState = "Off"
            partialText = ""
            rmsDb = 0f
            rmsCount = 0
            readyFired = false
            speechFired = false
            try {
                context.stopService(Intent(context, WakeWordService::class.java).apply { action = ACTION_STOP })
            } catch (e: Exception) {
                Log.w(TAG, "stopService failed", e)
            }
        }

        fun pause(context: Context) {
            paused = true
            val svc = instance
            if (svc != null) {
                svc.pauseListeningForExternal()
            } else if (enabled && status != "no_permission") {
                status = "paused"
                debugState = "Paused"
            }
        }

        fun resume(context: Context) {
            if (!enabled) return
            paused = false
            val svc = instance
            if (svc != null) {
                svc.resumeVoskIfReady()
            } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                start(context, preferredLang)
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

    private val worker = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    private var voskModel: Model? = null
    private var voskService: SpeechService? = null
    @Volatile private var voskLoading = false
    @Volatile private var voskDestroyed = false
    @Volatile private var wakeTriggeredForSession = false
    @Volatile private var headlessActive = false
    private var voskRestartRunnable: Runnable? = null

    // Headless lock-screen / screen-off / background turn components (never launch Activity).
    private var commandRecognizer: SpeechRecognizer? = null
    private var commandUseForcedLang = true
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var ttsSafetyRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        voskDestroyed = false
        Log.i(TAG, "Runtime ALIASES (${ALIASES.size}): ${ALIASES.joinToString(", ")}")
        Log.i(TAG, "Runtime grammar:ON (${GRAMMAR_PHRASES.size} phrases): ${GRAMMAR_PHRASES.joinToString(", ")}")
        Log.i(TAG, "Runtime ALIAS_MAP has 'friday': ${"friday" in ALIAS_MAP}, 'vision': ${"vision" in ALIAS_MAP}, 'jarvis': ${"jarvis" in ALIAS_MAP}, 'our group': ${hasOurGroupAlias()}")
        createNotificationChannel()
        initServiceTts()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                shutdownAndStop()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseListeningForExternal()
                return START_STICKY
            }
            ACTION_RESUME -> {
                paused = false
                resumeVoskIfReady()
                return START_STICKY
            }
            ACTION_UPDATE -> {
                val text = intent.getStringExtra(EXTRA_TEXT)
                if (!text.isNullOrBlank()) updateNotification(text)
                return START_STICKY
            }
            else -> {
                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val persistedEnabled = prefs.getBoolean(PREF_ENABLED, false)
                // If restarted by Android (intent == null) after wake toggle was turned OFF, stop cleanly.
                if (intent == null && !persistedEnabled) {
                    Log.i(TAG, "START_STICKY restart with wake disabled in prefs; stopping")
                    stopSelf()
                    return START_NOT_STICKY
                }
                val lang = intent?.getStringExtra(EXTRA_LANG) ?: prefs.getString(PREF_LANG, "ml-IN") ?: "ml-IN"
                preferredLang = if (lang.isBlank() || lang == "auto") "ml-IN" else lang
                enabled = true
                paused = false

                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Log.w(TAG, "onStartCommand without RECORD_AUDIO; stopping")
                    status = "no_permission"
                    blockedReason = "RECORD_AUDIO denied"
                    debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
                    lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
                    running = false
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (!startForegroundCompat(debugState.ifBlank { "Starting Vosk..." })) {
                    running = false
                    status = "error"
                    stopSelf()
                    return START_NOT_STICKY
                }

                running = true
                acquireWakeLock()
                if (!headlessActive && !paused) {
                    ensureVoskAndListen()
                }
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val stillEnabled = isWakeEnabledInPrefs(this)
        Log.i(TAG, "onTaskRemoved (app swiped from recents); wakeEnabled=$stillEnabled, running=$running")
        if (stillEnabled && running && !headlessActive && !paused) {
            ensureVoskAndListen()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron:WakeWordLock")
            wl.setReferenceCounted(false)
            wl.acquire()
            wakeLock = wl
            Log.i(TAG, "Partial WakeLock acquired")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire partial WakeLock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.i(TAG, "Partial WakeLock released")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release partial WakeLock", e)
        } finally {
            wakeLock = null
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
            blockedReason = "startForeground: $lastError"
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

    private fun clearVoskRestart() {
        voskRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        voskRestartRunnable = null
    }

    private fun stopVoskListening() {
        clearVoskRestart()
        val svc = voskService
        voskService = null
        if (svc != null) {
            try { svc.stop() } catch (_: Exception) {}
            try { svc.shutdown() } catch (_: Exception) {}
        }
    }

    private fun pauseListeningForExternal() {
        paused = true
        stopVoskListening()
        if (!headlessActive && enabled && status != "no_permission") {
            status = "paused"
            debugState = "Paused"
            updateNotification("Paused")
        }
    }

    private fun resumeVoskIfReady() {
        if (!enabled || paused || headlessActive || voskDestroyed) return
        ensureVoskAndListen()
    }

    private fun scheduleVoskRestart(delayMs: Long = VOSK_RESTART_MS) {
        clearVoskRestart()
        if (!enabled || paused || headlessActive || voskDestroyed) return
        restartCount += 1
        status = "restarting"
        val r = Runnable {
            voskRestartRunnable = null
            if (enabled && !paused && !headlessActive && !voskDestroyed) {
                ensureVoskAndListen()
            }
        }
        voskRestartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun modelDirectory(): File = File(filesDir, VOSK_MODEL_NAME)

    private fun isModelPresent(dir: File): Boolean =
        dir.isDirectory && File(dir, "conf/model.conf").isFile

    private fun ensureVoskAndListen() {
        if (voskDestroyed || !enabled || paused || headlessActive) return
        if (voskService != null) return
        val existingModel = voskModel
        if (existingModel != null) {
            startVoskListening(existingModel)
            return
        }
        if (voskLoading) return
        voskLoading = true
        langMode = "vosk (offline)"
        status = "starting"
        worker.execute {
            try {
                val modelDir = modelDirectory()
                if (!isModelPresent(modelDir)) {
                    downloadAndExtractModel(modelDir)
                }
                if (voskDestroyed || !enabled) {
                    voskLoading = false
                    return@execute
                }
                debugState = "Loading Vosk model..."
                updateNotification("Loading wake model...")
                val model = Model(modelDir.absolutePath)
                voskModel = model
                voskLoading = false
                mainHandler.post {
                    if (!voskDestroyed && enabled && !paused && !headlessActive) {
                        startVoskListening(model)
                    }
                }
            } catch (e: Exception) {
                voskLoading = false
                val msg = e.message ?: e.javaClass.simpleName
                Log.e(TAG, "Failed to prepare/load Vosk model", e)
                lastError = "Vosk: $msg"
                debugState = "Vosk err: $msg"
                status = "error"
                updateNotification("Wake error: $msg")
                scheduleVoskRestart(3_000L)
            }
        }
    }

    private fun downloadAndExtractModel(targetDir: File) {
        val zipFile = File(cacheDir, "$VOSK_MODEL_NAME.zip.part")
        val tmpExtract = File(filesDir, "${VOSK_MODEL_NAME}_tmp")
        try {
            if (tmpExtract.exists()) tmpExtract.deleteRecursively()
            if (zipFile.exists()) zipFile.delete()

            debugState = "Downloading Vosk model..."
            updateNotification("Downloading wake model...")
            Log.i(TAG, "Downloading Vosk model from $VOSK_MODEL_URL")

            val conn = (URL(VOSK_MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading Vosk model")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(zipFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (voskDestroyed || !enabled) throw InterruptedException("Cancelled")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (pct >= lastPct + 5 || pct == 100) {
                                lastPct = pct
                                val text = "Downloading wake model $pct%"
                                debugState = text
                                updateNotification(text)
                            }
                        }
                    }
                }
            }
            conn.disconnect()

            debugState = "Extracting wake model..."
            updateNotification("Extracting wake model...")
            tmpExtract.mkdirs()
            val canonicalRoot = tmpExtract.canonicalPath + File.separator
            ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val outFile = File(tmpExtract, entry.name)
                    if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
                        throw SecurityException("Zip path traversal blocked: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }

            val extractedModelDir = when {
                isModelPresent(tmpExtract) -> tmpExtract
                isModelPresent(File(tmpExtract, VOSK_MODEL_NAME)) -> File(tmpExtract, VOSK_MODEL_NAME)
                else -> throw IllegalStateException("Extracted archive missing conf/model.conf")
            }
            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!extractedModelDir.renameTo(targetDir)) {
                extractedModelDir.copyRecursively(targetDir, overwrite = true)
            }
            Log.i(TAG, "Vosk model ready at ${targetDir.absolutePath}")
        } finally {
            try { zipFile.delete() } catch (_: Exception) {}
            try { if (tmpExtract.exists()) tmpExtract.deleteRecursively() } catch (_: Exception) {}
        }
    }

    private fun startVoskListening(model: Model) {
        if (voskDestroyed || !enabled || paused || headlessActive) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status = "no_permission"
            blockedReason = "RECORD_AUDIO denied"
            lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
            debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
            return
        }
        stopVoskListening()
        wakeTriggeredForSession = false
        try {
            val recognizer = try {
                val grammarJson = JSONArray(GRAMMAR_PHRASES).toString()
                Recognizer(model, VOSK_SAMPLE_RATE, grammarJson).also {
                    grammarEnabled = true
                    Log.i(TAG, "Vosk Recognizer initialized with grammar:ON (${GRAMMAR_PHRASES.size} phrases)")
                }
            } catch (e: Exception) {
                grammarEnabled = false
                Log.w(TAG, "Vosk grammar init failed; falling back to free-form (grammar:OFF)", e)
                Recognizer(model, VOSK_SAMPLE_RATE)
            }
            val grammarTag = "grammar:${if (grammarEnabled) "ON" else "OFF"}"
            val svc = SpeechService(recognizer, VOSK_SAMPLE_RATE)
            voskService = svc
            startCalledCount += 1
            onMainThread = Looper.myLooper() == Looper.getMainLooper()
            readyFired = true
            speechFired = false
            blockedReason = ""
            status = "listening"
            langMode = "vosk ($grammarTag)"
            debugState = "Vosk listening ($grammarTag)"
            lastError = ""
            updateNotification("Ultron listening")
            Log.i(TAG, "Vosk SpeechService started (#$startCalledCount) $grammarTag aliases=${ALIASES.size} list=[${ALIASES.joinToString(", ")}]")

            fun evaluateVoskUtterance(source: String, rawText: String) {
                val normalized = normalizeAliasKey(rawText)
                val matched = matchWakeAlias(rawText)
                val compareLog = "heard=\"$normalized\" match:${if (matched != null) "YES" else "NO"}"
                lastCompare = compareLog
                Log.i(TAG, "Vosk $source $compareLog" + if (matched != null) " (wake:$matched)" else "")
                if (matched != null) {
                    handleWakeDetected(rawText, matched)
                }
            }

            svc.startListening(object : VoskListener {
                override fun onPartialResult(hypothesis: String?) {
                    if (wakeTriggeredForSession || paused || headlessActive) return
                    val text = extractVoskText(hypothesis, "partial")
                    if (text.isEmpty() || text == "[unk]") return
                    speechFired = true
                    partialText = text
                    lastHeard = text
                    evaluateVoskUtterance("partial", text)
                }

                override fun onResult(hypothesis: String?) {
                    if (wakeTriggeredForSession || paused || headlessActive) return
                    val text = extractVoskText(hypothesis, "text")
                    partialText = ""
                    if (text.isEmpty() || text == "[unk]") return
                    speechFired = true
                    lastHeard = text
                    evaluateVoskUtterance("final", text)
                }

                override fun onFinalResult(hypothesis: String?) {
                    onResult(hypothesis)
                }

                override fun onError(exception: Exception?) {
                    if (voskDestroyed || !enabled || paused || headlessActive) return
                    val msg = exception?.message ?: exception?.javaClass?.simpleName ?: "unknown"
                    Log.w(TAG, "Vosk onError: $msg", exception)
                    lastError = "Vosk: $msg"
                    debugState = "Vosk err: $msg"
                    stopVoskListening()
                    scheduleVoskRestart(VOSK_RESTART_MS)
                }

                override fun onTimeout() {
                    if (voskDestroyed || !enabled || paused || headlessActive) return
                    stopVoskListening()
                    scheduleVoskRestart(250L)
                }
            })
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "Failed to start Vosk SpeechService", e)
            lastError = "Vosk start: $msg"
            debugState = "Vosk start err: $msg"
            status = "error"
            scheduleVoskRestart(VOSK_RESTART_MS)
        }
    }

    private fun extractVoskText(json: String?, key: String): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString(key, "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun detectScreenState(): Pair<String, Boolean> {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = pm?.isInteractive ?: true
        val locked = km?.isKeyguardLocked ?: false
        val label = when {
            !interactive -> "off"
            locked -> "off (locked)"
            else -> "on"
        }
        return Pair(label, !interactive || locked)
    }

    private fun handleWakeDetected(rawText: String, matchedAlias: String) {
        if (wakeTriggeredForSession) return
        wakeTriggeredForSession = true
        wakeCount += 1

        val (screenLabel, screenOffOrLocked) = detectScreenState()
        screenAtWake = screenLabel
        lastWakeAlias = matchedAlias
        val wakeTag = "wake:$matchedAlias"
        Log.i(TAG, "$wakeTag count=#$wakeCount (raw=\"$rawText\", screen=$screenLabel, appInForeground=$appInForeground)")

        // Immediate tactile + audible confirmation.
        vibrateAndBeep(this)

        // Release AudioRecord before Google recognizer or foreground mic uses it.
        stopVoskListening()
        partialText = ""

        if (!screenOffOrLocked && appInForeground) {
            // App is open and unlocked: let the HUD handle command + reply + resume.
            paused = true
            status = "paused"
            debugState = "$wakeTag (screen:$screenLabel)"
            wakeText = rawText
            wakeSeq += 1L
            return
        }

        // Screen off, locked, or app backgrounded/swiped: DO NOT launch MainActivity.
        // Handle beep -> Google recognizer -> Gemini -> TTS -> resume Vosk right here.
        headlessActive = true
        commandUseForcedLang = true
        val inlineCommand = stripWakeWord(rawText)?.trim().orEmpty()
        if (inlineCommand.length >= 4) {
            debugState = "$wakeTag · Thinking..."
            updateNotification("Thinking...")
            answerHeadlessly(inlineCommand)
        } else {
            debugState = "$wakeTag · Listening (screen:$screenLabel)"
            updateNotification("Listening for command...")
            mainHandler.postDelayed({ startHeadlessCommandRecognizer() }, COMMAND_START_DELAY_MS)
        }
    }

    private fun stopCommandRecognizer() {
        val r = commandRecognizer
        commandRecognizer = null
        if (r != null) {
            try { r.cancel() } catch (_: Exception) {}
            try { r.destroy() } catch (_: Exception) {}
        }
    }

    private fun startHeadlessCommandRecognizer() {
        if (voskDestroyed || !enabled) {
            finishHeadlessTurn()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.e(TAG, "Headless SpeechRecognizer unavailable")
            lastError = "No speech recognizer"
            speakHeadlessly("Sorry, speech recognition is unavailable.")
            return
        }
        stopCommandRecognizer()
        val lang = if (commandUseForcedLang) preferredLang else null
        status = "listening"
        debugState = "Command listening (${lang ?: "default"})"
        val r = try {
            SpeechRecognizer.createSpeechRecognizer(this).also { commandRecognizer = it }
        } catch (e: Exception) {
            Log.e(TAG, "Headless createSpeechRecognizer failed", e)
            lastError = "Cmd init: ${e.message ?: e.javaClass.simpleName}"
            finishHeadlessTurn()
            return
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.i(TAG, "Headless command ready (lang=${lang ?: "default"})")
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                rmsDb = rmsdB
                rmsCount += 1
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (t.isNotEmpty()) partialText = t
            }
            override fun onResults(results: Bundle) {
                if (commandRecognizer !== r) return
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                stopCommandRecognizer()
                partialText = ""
                if (text.isEmpty()) {
                    Log.i(TAG, "Headless command empty; resuming Vosk")
                    finishHeadlessTurn()
                    return
                }
                lastHeard = text
                Log.i(TAG, "Headless command heard: $text")
                answerHeadlessly(text)
            }
            override fun onError(error: Int) {
                if (commandRecognizer !== r) return
                Log.w(TAG, "Headless command onError=$error (lang=${lang ?: "default"})")
                lastError = "Cmd error $error"
                stopCommandRecognizer()
                if ((error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) && commandUseForcedLang) {
                    commandUseForcedLang = false
                    mainHandler.postDelayed({ startHeadlessCommandRecognizer() }, 250L)
                    return
                }
                finishHeadlessTurn()
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!lang.isNullOrBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 5_000L)
        }
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Headless startListening failed", e)
            lastError = "Cmd start: ${e.message ?: e.javaClass.simpleName}"
            finishHeadlessTurn()
        }
    }

    private fun readVaultJson(): JSONObject? {
        return try {
            val prefs = getSharedPreferences(VAULT_PREFS, Context.MODE_PRIVATE)
            val ivB64 = prefs.getString(VAULT_IV, null) ?: return null
            val ctB64 = prefs.getString(VAULT_CT, null) ?: return null
            if (ivB64.isEmpty() || ctB64.isEmpty()) return null
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = ks.getKey(VAULT_ALIAS, null) as? SecretKey ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
            JSONObject(String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "Headless vault read failed", e)
            null
        }
    }

    private data class HeadlessRoute(val url: String, val key: String, val model: String, val provider: String)

    private fun pickHeadlessRoute(vault: JSONObject?): List<HeadlessRoute> {
        if (vault == null) return emptyList()
        val linkSecrets = vault.optJSONObject("linkSecrets")
        val pcKeys = vault.optJSONObject("pcKeys")
        fun keyFor(name: String): String {
            val a = linkSecrets?.optString(name, "").orEmpty()
            if (a.isNotEmpty()) return a
            return pcKeys?.optString(name, "").orEmpty()
        }
        val routes = mutableListOf<HeadlessRoute>()
        val googleKey = keyFor("google")
        if (googleKey.isNotEmpty()) {
            routes.add(HeadlessRoute("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", googleKey, "gemini-3.5-flash-lite", "google"))
            routes.add(HeadlessRoute("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", googleKey, "gemini-3.8-flash", "google"))
        }
        val nvidiaKey = keyFor("nvidia")
        if (nvidiaKey.isNotEmpty()) {
            routes.add(HeadlessRoute("https://integrate.api.nvidia.com/v1/chat/completions", nvidiaKey, "nvidia/nemotron-3.5-lightning-30b-a3b", "nvidia"))
        }
        val openrouterKey = keyFor("openrouter")
        if (openrouterKey.isNotEmpty()) {
            routes.add(HeadlessRoute("https://openrouter.ai/api/v1/chat/completions", openrouterKey, "nvidia/nemotron-3.5-lightning:free", "openrouter"))
        }
        return routes
    }

    private fun answerHeadlessly(commandText: String) {
        status = "thinking"
        debugState = "Thinking..."
        updateNotification("Thinking...")
        worker.execute {
            val routes = pickHeadlessRoute(readVaultJson())
            if (routes.isEmpty()) {
                speakHeadlessly("Please add a Gemini API key in the app first.")
                return@execute
            }
            val sysPrompt = "You are Ultron, a concise voice assistant. Reply in one to three short spoken sentences with no markdown. If the user speaks Malayalam, reply in Malayalam script (ml-IN). If the user speaks English, reply in English."
            val messages = JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                put(JSONObject().put("role", "user").put("content", commandText))
            }
            for (route in routes) {
                var conn: HttpURLConnection? = null
                try {
                    val body = JSONObject().apply {
                        put("model", route.model)
                        put("messages", messages)
                        if (route.provider == "google") {
                            put("reasoning_effort", "low")
                            put("max_tokens", 1000)
                        } else {
                            put("reasoning_effort", "none")
                            put("max_tokens", 300)
                        }
                    }
                    conn = (URL(route.url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 10_000
                        readTimeout = 25_000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("Authorization", "Bearer ${route.key}")
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        Log.w(TAG, "Headless ${route.provider}/${route.model} HTTP $code")
                        continue
                    }
                    val respText = conn.inputStream.bufferedReader().use { it.readText() }
                    val reply = JSONObject(respText)
                        .optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content", "")
                        ?.trim()
                        .orEmpty()
                    if (reply.isNotEmpty()) {
                        Log.i(TAG, "Headless reply from ${route.provider}/${route.model} (len=${reply.length})")
                        speakHeadlessly(reply)
                        return@execute
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Headless ${route.provider}/${route.model} failed: ${e.javaClass.simpleName}")
                } finally {
                    conn?.disconnect()
                }
            }
            speakHeadlessly("Sorry, I could not reach the brain right now.")
        }
    }

    private fun initServiceTts() {
        try {
            tts = TextToSpeech(this) { initStatus ->
                ttsReady = initStatus == TextToSpeech.SUCCESS
                val t = tts
                if (!ttsReady || t == null) {
                    Log.e(TAG, "Service TTS init failed status=$initStatus")
                    return@TextToSpeech
                }
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {
                        Log.i(TAG, "Service TTS onStart id=$id")
                    }
                    override fun onDone(id: String?) {
                        Log.i(TAG, "Service TTS onDone id=$id")
                        mainHandler.post { finishHeadlessTurn() }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        Log.e(TAG, "Service TTS onError id=$id")
                        mainHandler.post { finishHeadlessTurn() }
                    }
                    override fun onError(id: String?, errorCode: Int) {
                        Log.e(TAG, "Service TTS onError id=$id code=$errorCode")
                        mainHandler.post { finishHeadlessTurn() }
                    }
                })
                Log.i(TAG, "Service TTS ready engine=${t.defaultEngine}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize service TTS", e)
        }
    }

    private fun findMalayalamVoice(t: TextToSpeech): Voice? {
        return try {
            t.voices.orEmpty()
                .filter { it.locale.language.equals("ml", ignoreCase = true) }
                .sortedWith(
                    compareByDescending<Voice> { it.locale.country.equals("IN", ignoreCase = true) }
                        .thenBy { it.isNetworkConnectionRequired }
                        .thenByDescending { it.quality }
                )
                .firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun speakHeadlessly(text: String) {
        mainHandler.post {
            val t = tts
            if (!ttsReady || t == null) {
                Log.e(TAG, "Headless TTS not ready")
                finishHeadlessTurn()
                return@post
            }
            val isMl = MALAYALAM_SCRIPT.containsMatchIn(text) || MANGLISH_WORDS.containsMatchIn(text)
            if (isMl) {
                val r = t.setLanguage(MALAYALAM_LOCALE)
                Log.i(TAG, "Headless setLanguage(ml-IN)=$r")
                if (r < TextToSpeech.LANG_AVAILABLE || t.voice?.locale?.language?.equals("ml", ignoreCase = true) != true) {
                    findMalayalamVoice(t)?.let { v ->
                        val vr = t.setVoice(v)
                        Log.i(TAG, "Headless setVoice(${v.name})=$vr")
                    }
                }
            } else {
                t.setLanguage(Locale.US)
            }
            status = "speaking"
            debugState = "Speaking..."
            updateNotification("Speaking...")
            clearTtsSafetyTimeout()
            val safety = Runnable {
                Log.w(TAG, "Headless TTS safety timeout; resuming Vosk")
                finishHeadlessTurn()
            }
            ttsSafetyRunnable = safety
            mainHandler.postDelayed(safety, TTS_SAFETY_TIMEOUT_MS)

            val id = UUID.randomUUID().toString()
            val res = t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (res == TextToSpeech.ERROR) {
                Log.e(TAG, "Headless TTS speak() returned ERROR")
                finishHeadlessTurn()
            }
        }
    }

    private fun clearTtsSafetyTimeout() {
        ttsSafetyRunnable?.let { mainHandler.removeCallbacks(it) }
        ttsSafetyRunnable = null
    }

    private fun finishHeadlessTurn() {
        clearTtsSafetyTimeout()
        stopCommandRecognizer()
        headlessActive = false
        wakeTriggeredForSession = false
        if (enabled && !paused && !voskDestroyed) {
            debugState = "Vosk listening"
            updateNotification("Ultron listening")
            ensureVoskAndListen()
        }
    }

    private fun shutdownAndStop() {
        enabled = false
        paused = false
        headlessActive = false
        running = false
        voskDestroyed = true
        clearTtsSafetyTimeout()
        clearVoskRestart()
        mainHandler.post { stopCommandRecognizer() }
        stopVoskListening()
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
        releaseWakeLock()
        stopForegroundCompat()
        status = "off"
        debugState = "Off"
        partialText = ""
        lastWakeAlias = ""
        lastCompare = ""
        grammarEnabled = false
        rmsDb = 0f
        rmsCount = 0
        readyFired = false
        speechFired = false
        stopSelf()
    }

    override fun onDestroy() {
        voskDestroyed = true
        clearTtsSafetyTimeout()
        clearVoskRestart()
        stopCommandRecognizer()
        stopVoskListening()
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        try { toneGenerator?.release() } catch (_: Exception) {}
        toneGenerator = null
        try { worker.shutdownNow() } catch (_: Exception) {}
        releaseWakeLock()
        if (instance === this) instance = null
        running = false
        super.onDestroy()
    }
}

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
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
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
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wake-up Talk Mode foreground service:
 * - Bypasses silent / DND using AudioAttributes.USAGE_ALARM (STREAM_ALARM) like a real alarm clock.
 * - Gradually ramps alarm volume from 30% -> 100% and restores original volume on stop.
 * - Launches full-screen WakeUpActivity even when locked / app closed.
 * - Uses strictly on-device SpeechRecognizer (createOnDeviceSpeechRecognizer, ml-IN, EXTRA_PREFER_OFFLINE)
 *   during alarm ringing — never falls back to cloud and does not use Vosk.
 * - Matches ONLY limited Stop / Snooze vocabulary (English/Manglish + Malayalam script).
 * - Ducks alarm tone volume in a cycle and immediately when speech is detected.
 * - Safety limit: max 10 minutes, then auto-stop and log "no response".
 */
class WakeUpService : Service() {
    companion object {
        private const val TAG = "WakeUpService"
        private const val CHANNEL_ID = "ultron_wakeup_alarm_channel"
        private const val MISSED_CHANNEL_ID = "ultron_wakeup_missed_channel"
        private const val NOTIFICATION_ID = 7701
        private const val MISSED_NOTIFICATION_ID = 7702

        const val ACTION_START = "com.ultron.phone.WAKEUP_START"
        const val ACTION_STOP = "com.ultron.phone.WAKEUP_STOP"
        const val ACTION_SNOOZE = "com.ultron.phone.WAKEUP_SNOOZE"
        const val EXTRA_ID = "id"
        const val EXTRA_TASK = "task"
        const val EXTRA_REASON = "reason"

        const val OFFLINE_UNAVAILABLE_MSG = "വോയ്‌സ് പ്രവർത്തിക്കില്ല, ബട്ടൺ അമർത്തണം."
        const val LANG_PRIMARY = "en-IN"
        const val LANG_FALLBACK = "en-US"
        const val SNOOZED_MSG = "Snoozed 5 minute"
        const val ALARM_HINT_TEXT = "Parayu: I am awake / Ok / Morning / Stop  |  Snooze = 5 minute"

        private const val MAX_DURATION_MS = 10L * 60L * 1000L
        private const val SNOOZE_MS = 5L * 60L * 1000L
        private const val GAP_LISTEN_MS = 30_000L
        private const val TONE_LOUD_MS = 2_500L
        private const val DUCK_RESTORE_MS = 3_500L
        private const val MIN_ALARM_VOL_PCT = 50
        private const val RAMP_DURATION_MS = 30_000L
        private const val RAMP_TICK_MS = 2_000L
        private const val FIRST_TTS_DELAY_MS = 2_500L
        private const val RECOVER_DELAY_MS = 350L
        private const val BUSY_DELAY_MS = 650L
        private const val HARDWARE_DELAY_MS = 1_500L
        private const val OK_CONFIRM_WINDOW_MS = 5_000L
        private const val VOL_TONE_LOUD = 1.0f
        private const val VOL_TONE_DUCKED = 0.22f
        private const val VOL_TONE_SPEECH = 0.10f

        @Volatile var active: Boolean = false
        @Volatile var currentTask: String = ""
        @Volatile var currentLine: String = ""
        @Volatile var statusLabel: String = "Starting..."
        @Volatile var lastHeard: String = ""
        @Volatile var volumePercent: Int = MIN_ALARM_VOL_PCT
        @Volatile var elapsedSeconds: Int = 0
        @Volatile var alarmDucked: Boolean = false
        @Volatile var listenLoopCount: Int = 0
        @Volatile var activeOfflineLang: String = LANG_PRIMARY
        @Volatile var offlineVoiceReady: Boolean = false
        @Volatile var offlineVoiceError: String = ""
        @Volatile var offlineVoiceDetail: String = ""
        @Volatile var offlineInstalledLangs: String = ""
        @Volatile var offlineTtsReady: Boolean = false
        @Volatile var offlineTtsVoice: String = ""
        @Volatile var lastRecognizerError: String = ""

        private val MALAYALAM_LOCALE = Locale("ml", "IN")

        // English offline-only limited vocabulary with fuzzy ASR variants.
        // SNOOZE: snooze, snooze 5 minutes, five minutes (always 5 minutes).
        private val SNOOZE_RE = Regex(
            "\\b(?:snooz\\w*|snuz\\w*|snoos\\w*|snuse\\w*|snoz\\w*|snus\\w*|snews|5\\s*(?:min|mins|minute|minutes)|five\\s*(?:min|mins|minute|minutes))\\b",
            RegexOption.IGNORE_CASE
        )

        // STOP (fast — accepted immediately from partial OR final):
        // "I am awake", "I'm awake", "awake", "okay", "morning", "good morning", "stop" (+ fuzzy ASR mishears).
        private val STOP_FAST_RE = Regex(
            "\\b(?:(?:i\\s+am|i'm|im|am)\\s+a?\\s*wak\\w*|awake|a\\s+wake|awaken|awek|awke|okay|okey|oke|good\\s+mornin\\w*|good\\s+mourning|mornin\\w*|mourning|moning|stop(?:ped|ping|s)?|stahp|stok|stob)\\b",
            RegexOption.IGNORE_CASE
        )

        // Short "ok" ONLY — must come from final result OR repeated/confirmed partial to prevent false alarm-tone triggers.
        private val OK_SHORT_RE = Regex(
            "\\b(?:ok|o\\s+k)\\b",
            RegexOption.IGNORE_CASE
        )

        // Keep lines free of exact Stop/Snooze trigger words so alarm TTS never self-triggers.
        private val WAKE_LINES_ML = listOf(
            "ഹലോ! സമയം ആയി, എഴുന്നേൽക്കൂ! ഞാൻ ഉണർത്താൻ വിളിക്കുകയാണ്.",
            "ഹേയ്, ഇനിയും ഉറങ്ങുകയാണോ? ഉണർന്ന് മുഖം കഴുകൂ!",
            "നിന്റെ അലാം അടിക്കുകയാണ്, ഒന്ന് പ്രതികരിക്കൂ!",
            "സമയം പോകുന്നുണ്ട് കേട്ടോ, ഉറക്കം കഴിഞ്ഞു, എഴുന്നേൽക്കൂ!",
            "ഹലോ! ഞാൻ സംസാരിക്കുന്നത് കേൾക്കുന്നുണ്ടോ? ഒന്ന് മറുപടി തരൂ.",
            "രാവിലെ ആയി, പുതിയ ദിവസം തുടങ്ങാം, ഒരു ഗ്ലാസ് വെള്ളം കുടിക്കൂ!",
            "ഇനിയും മറുപടി കിട്ടിയില്ലല്ലോ! നീ ഉണരുന്നതുവരെ ഞാൻ തുടരും.",
            "കണ്ണു തുറക്കൂ, ഒന്ന് എഴുന്നേൽക്കൂ! കുറച്ചു നേരം കൂടി വേണമെങ്കിൽ പറയാം.",
            "ഹലോ കൂട്ടുകാരാ, ഇനിയുള്ള നിമിഷങ്ങൾ വളരെ പ്രധാനമാണ്, എഴുന്നേൽക്കൂ!",
            "ഉറക്കം മാറി എന്ന് അറിയിച്ചാൽ ഉടൻ അലാം നിർത്താം.",
            "ഇന്ന് ചെയ്യാൻ ഒരുപാട് കാര്യങ്ങൾ ഉണ്ട്, എഴുന്നേൽക്കാൻ നേരമായി!",
            "ഒന്ന് സംസാരിക്കൂ! എഴുന്നേൽക്കൂ, ഞാൻ കാത്തിരിക്കുകയാണ്.",
        )

        fun normalizeCommandText(raw: String): String =
            raw.lowercase(Locale.US)
                .replace('\u2019', '\'')
                .replace('\u2018', '\'')
                .replace(Regex("[^a-z0-9'\\s]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

        fun buildOfflineIntent(lang: String = activeOfflineLang): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
        }

        fun recognizerErrorName(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT ($code)"
            SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK ($code)"
            SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO ($code)"
            SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER ($code)"
            SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT ($code)"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT ($code)"
            SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH ($code)"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY ($code)"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS ($code)"
            10 -> "ERROR_TOO_MANY_REQUESTS (10)"
            11 -> "ERROR_SERVER_DISCONNECTED (11)"
            12 -> "ERROR_LANGUAGE_NOT_SUPPORTED (12)"
            13 -> "ERROR_LANGUAGE_UNAVAILABLE (13)"
            else -> "ERROR_$code ($code)"
        }

        private fun matchesLangTag(tag: String, target: String): Boolean =
            tag.trim().replace('_', '-').equals(target, ignoreCase = true)

        private fun readRecentWakeupLog(context: Context): String {
            val all = ReminderDebugLog.read(context)
            if (all.isBlank()) return ""
            return all.lines()
                .filter { it.contains("wakeup:") || it.contains("offline_alarm:") }
                .takeLast(14)
                .joinToString("\n")
        }

        private fun findOfflineMalayalamVoice(t: TextToSpeech): Voice? {
            return try {
                t.voices.orEmpty()
                    .filter { it.locale.language.equals("ml", ignoreCase = true) && !it.isNetworkConnectionRequired }
                    .sortedWith(
                        compareByDescending<Voice> { it.locale.country.equals("IN", ignoreCase = true) }
                            .thenByDescending { it.quality }
                    )
                    .firstOrNull()
            } catch (_: Exception) {
                null
            }
        }

        private fun updateOfflineTtsStatus(t: TextToSpeech) {
            val offlineVoice = findOfflineMalayalamVoice(t)
            offlineTtsReady = offlineVoice != null
            offlineTtsVoice = offlineVoice?.name.orEmpty()
        }

        /**
         * Verifies on-device English speech recognition (en-IN primary, en-US fallback)
         * via Android 13+ checkRecognitionSupport, plus offline Malayalam TTS voice availability.
         * Never touches cloud recognition or Vosk.
         */
        fun checkOfflineAlarmReadiness(
            context: Context,
            ttsRef: TextToSpeech? = null,
            onResult: (JSONObject) -> Unit
        ) {
            val appCtx = context.applicationContext
            val handler = Handler(Looper.getMainLooper())
            val sdk = Build.VERSION.SDK_INT
            val micGranted = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val onDeviceAvail = sdk >= Build.VERSION_CODES.S && try {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx)
            } catch (_: Exception) {
                false
            }

            val result = JSONObject()
                .put("androidSdk", sdk)
                .put("micPermission", micGranted)
                .put("onDeviceAvailable", onDeviceAvail)
                .put("activeLang", activeOfflineLang)
                .put("hasEnInstalled", false)
                .put("hasEnInInstalled", false)
                .put("hasEnUsInstalled", false)
                .put("installedLanguages", JSONArray())
                .put("pendingLanguages", JSONArray())
                .put("supportedLanguages", JSONArray())
                .put("ready", false)
                .put("error", "")
                .put("ttsMlOfflineReady", offlineTtsReady)
                .put("ttsMlVoiceName", offlineTtsVoice)
                .put("lastRecognizerError", lastRecognizerError)
                .put("recentLog", readRecentWakeupLog(appCtx))

            val sttDone = AtomicBoolean(false)
            val ttsDone = AtomicBoolean(false)
            val emitted = AtomicBoolean(false)

            fun maybeEmit() {
                if (sttDone.get() && ttsDone.get() && emitted.compareAndSet(false, true)) {
                    val ready = result.optBoolean("ready", false)
                    val err = result.optString("error", "")
                    val lang = result.optString("activeLang", activeOfflineLang)
                    val ttsOk = result.optBoolean("ttsMlOfflineReady", false)
                    val ttsName = result.optString("ttsMlVoiceName", "")
                    ReminderDebugLog.append(
                        appCtx,
                        "offline_alarm:check ready=$ready lang=$lang ttsOffline=$ttsOk${if (ttsName.isNotEmpty()) "($ttsName)" else ""}${if (err.isNotEmpty()) " err=$err" else ""}"
                    )
                    result.put("recentLog", readRecentWakeupLog(appCtx))
                    onResult(result)
                }
            }

            // 1. Offline Malayalam TTS check.
            val existingVoice = ttsRef?.let {
                try {
                    if (!it.voices.isNullOrEmpty()) it else null
                } catch (_: Exception) {
                    null
                }
            }
            if (existingVoice != null) {
                updateOfflineTtsStatus(existingVoice)
                result.put("ttsMlOfflineReady", offlineTtsReady).put("ttsMlVoiceName", offlineTtsVoice)
                ttsDone.set(true)
            } else {
                var tmpTts: TextToSpeech? = null
                val finishTmpTts: () -> Unit = {
                    if (ttsDone.compareAndSet(false, true)) {
                        try { tmpTts?.shutdown() } catch (_: Exception) {}
                        tmpTts = null
                        maybeEmit()
                    }
                }
                handler.post {
                    try {
                        tmpTts = TextToSpeech(appCtx) { status ->
                            handler.post {
                                val t = tmpTts
                                if (status == TextToSpeech.SUCCESS && t != null) {
                                    updateOfflineTtsStatus(t)
                                    result.put("ttsMlOfflineReady", offlineTtsReady).put("ttsMlVoiceName", offlineTtsVoice)
                                }
                                finishTmpTts()
                            }
                        }
                    } catch (e: Exception) {
                        result.put("ttsError", "${e.javaClass.simpleName}: ${e.message}")
                        finishTmpTts()
                    }
                }
                handler.postDelayed(finishTmpTts, 3_500L)
            }

            // 2. On-device ml-IN SpeechRecognizer check.
            if (sdk < Build.VERSION_CODES.S) {
                result.put("error", "Android 12+ (API 31) required for on-device SpeechRecognizer (SDK $sdk)")
                sttDone.set(true)
                maybeEmit()
                return
            }
            if (!onDeviceAvail) {
                result.put("error", "isOnDeviceRecognitionAvailable() returned false")
                sttDone.set(true)
                maybeEmit()
                return
            }
            if (!micGranted) {
                result.put("error", "RECORD_AUDIO permission not granted")
                sttDone.set(true)
                maybeEmit()
                return
            }

            handler.post {
                var probe: SpeechRecognizer? = null
                val finishStt: () -> Unit = {
                    if (sttDone.compareAndSet(false, true)) {
                        try { probe?.destroy() } catch (_: Exception) {}
                        probe = null
                        maybeEmit()
                    }
                }
                try {
                    probe = SpeechRecognizer.createOnDeviceSpeechRecognizer(appCtx)
                } catch (e: Exception) {
                    val msg = "createOnDeviceSpeechRecognizer failed: ${e.javaClass.simpleName}: ${e.message}"
                    result.put("error", msg)
                    Log.w(TAG, msg)
                    finishStt()
                    return@post
                }

                if (sdk >= Build.VERSION_CODES.TIRAMISU) {
                    val timeout = Runnable {
                        if (!sttDone.get()) {
                            result.put("error", "checkRecognitionSupport timed out (4s)")
                            finishStt()
                        }
                    }
                    handler.postDelayed(timeout, 4_000L)
                    try {
                        probe?.checkRecognitionSupport(
                            buildOfflineIntent(LANG_PRIMARY),
                            ContextCompat.getMainExecutor(appCtx),
                            object : RecognitionSupportCallback {
                                override fun onSupportResult(support: RecognitionSupport) {
                                    handler.removeCallbacks(timeout)
                                    val installed = support.installedOnDeviceLanguages.orEmpty()
                                    val pending = support.pendingOnDeviceLanguages.orEmpty()
                                    val supported = support.supportedOnDeviceLanguages.orEmpty()
                                    val hasEnIn = installed.any { matchesLangTag(it, LANG_PRIMARY) }
                                    val hasEnUs = installed.any { matchesLangTag(it, LANG_FALLBACK) }
                                    val chosen = when {
                                        hasEnIn -> LANG_PRIMARY
                                        hasEnUs -> LANG_FALLBACK
                                        else -> ""
                                    }
                                    val hasEn = chosen.isNotEmpty()
                                    if (hasEn) activeOfflineLang = chosen
                                    offlineInstalledLangs = installed.joinToString(", ")
                                    result.put("installedLanguages", JSONArray(installed))
                                        .put("pendingLanguages", JSONArray(pending))
                                        .put("supportedLanguages", JSONArray(supported))
                                        .put("hasEnInInstalled", hasEnIn)
                                        .put("hasEnUsInstalled", hasEnUs)
                                        .put("hasEnInstalled", hasEn)
                                        .put("activeLang", if (hasEn) chosen else LANG_PRIMARY)
                                        .put("ready", hasEn && micGranted)
                                    if (!hasEn) {
                                        val pendingEn = pending.any { matchesLangTag(it, LANG_PRIMARY) || matchesLangTag(it, LANG_FALLBACK) }
                                        result.put(
                                            "error",
                                            if (pendingEn) "en-IN / en-US download pending on device"
                                            else "en-IN / en-US not in installedOnDeviceLanguages (installed: ${installed.joinToString(", ").ifBlank { "none" }})"
                                        )
                                    }
                                    finishStt()
                                }

                                override fun onError(error: Int) {
                                    handler.removeCallbacks(timeout)
                                    val err = "checkRecognitionSupport failed: ${recognizerErrorName(error)}"
                                    result.put("error", err)
                                    Log.w(TAG, err)
                                    finishStt()
                                }
                            }
                        )
                    } catch (e: Exception) {
                        handler.removeCallbacks(timeout)
                        val err = "checkRecognitionSupport threw: ${e.javaClass.simpleName}: ${e.message}"
                        result.put("error", err)
                        Log.w(TAG, err)
                        finishStt()
                    }
                } else {
                    // API 31-32: recognizer created cleanly, but checkRecognitionSupport requires API 33.
                    result.put("ready", true)
                        .put("hasEnInstalled", true)
                        .put("activeLang", LANG_PRIMARY)
                        .put("error", "API $sdk: cannot query installedOnDeviceLanguages; verify en-IN/en-US pack in Google settings")
                    finishStt()
                }
            }
        }

        fun start(context: Context, id: Int, task: String): Boolean {
            val intent = Intent(context, WakeUpService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_TASK, task)
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start WakeUpService: ${e.javaClass.simpleName}: ${e.message}")
                ReminderDebugLog.append(context, "wakeup:fgs_failed err=${e.javaClass.simpleName}")
                false
            }
        }

        fun sendStop(context: Context, reason: String) {
            try {
                context.startService(Intent(context, WakeUpService::class.java).apply {
                    action = ACTION_STOP
                    putExtra(EXTRA_REASON, reason)
                })
            } catch (_: Exception) {}
        }

        fun sendSnooze(context: Context, reason: String) {
            try {
                context.startService(Intent(context, WakeUpService::class.java).apply {
                    action = ACTION_SNOOZE
                    putExtra(EXTRA_REASON, reason)
                })
            } catch (_: Exception) {}
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenLock: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var alarmPlayer: MediaPlayer? = null
    private var recognizer: SpeechRecognizer? = null
    private var audioManager: AudioManager? = null
    private var originalAlarmVol = -1
    private var maxAlarmVol = 1
    private var startedAtMs = 0L
    private var alarmId = 1
    private var cycle = 0
    private var finishing = false
    private var wakeServiceWasRunning = false
    private var speechHeardThisGap = false
    private var ttsSpeaking = false
    private var userSpeakingNow = false
    private var offlineRecognizerFatal = false
    private var consecutiveRecErrors = 0
    private var triedFallbackLang = false
    private var okPartialConfirmCount = 0
    private var lastOkPartialAtMs = 0L
    private var lastLoggedPartial = ""
    private var currentRampPct = MIN_ALARM_VOL_PCT

    private var loopRunnable: Runnable? = null
    private var elapsedRunnable: Runnable? = null
    private var safetyRunnable: Runnable? = null
    private var toneStopRunnable: Runnable? = null
    private var toneDuckRunnable: Runnable? = null
    private var unduckRunnable: Runnable? = null
    private var rampRunnable: Runnable? = null
    private var recRestartRunnable: Runnable? = null
    private var firstTtsRunnable: Runnable? = null
    private var ttsWatchdogRunnable: Runnable? = null
    private var gapEndRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "stop_action"
                finishWakeUp(reason = reason, spokenWrap = "Good morning! നീ എഴുന്നേറ്റല്ലോ. ഒരു നല്ല ദിവസം ആശംസിക്കുന്നു!", snooze = false)
                return START_NOT_STICKY
            }
            ACTION_SNOOZE -> {
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "snooze_action"
                finishWakeUp(reason = reason, spokenWrap = "ശരി, 5 മിനിറ്റ് കഴിഞ്ഞ് വീണ്ടും വിളിക്കാം.", snooze = true)
                return START_NOT_STICKY
            }
            else -> {
                val id = intent?.getIntExtra(EXTRA_ID, 1) ?: 1
                val task = intent?.getStringExtra(EXTRA_TASK).orEmpty().ifBlank { "Wake-up Alarm" }
                if (active) {
                    launchFullScreenActivity()
                    return START_STICKY
                }
                beginWakeUp(id, task)
                return START_STICKY
            }
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Ultron Wake-up Alarm",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Full-screen repeating wake-up talk alarm that bypasses silent/DND"
            setBypassDnd(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            // WakeUpService plays TTS + alarm tone directly on STREAM_ALARM.
            setSound(null, null)
            enableVibration(true)
            setShowBadge(true)
        }
        nm.createNotificationChannel(ch)

        val missed = NotificationChannel(
            MISSED_CHANNEL_ID,
            "Missed Wake-up Alarms",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Logs when a wake-up alarm stopped after 10 minutes with no response"
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(missed)
    }

    private fun buildNotification(task: String): Notification {
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val fullIntent = Intent(this, WakeUpActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val fullPi = PendingIntent.getActivity(this, 7001, fullIntent, piFlags)

        val stopPi = PendingIntent.getService(
            this,
            7002,
            Intent(this, WakeUpService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_REASON, "notif_stop")
            },
            piFlags
        )
        val snoozePi = PendingIntent.getService(
            this,
            7003,
            Intent(this, WakeUpService::class.java).apply {
                action = ACTION_SNOOZE
                putExtra(EXTRA_REASON, "notif_snooze")
            },
            piFlags
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ultron Wake-up Alarm")
            .setContentText(task.ifBlank { "എഴുന്നേൽക്കൂ!" })
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(fullPi)
            .setFullScreenIntent(fullPi, true)
            .addAction(0, "Stop", stopPi)
            .addAction(0, "Snooze 5 min", snoozePi)
            .build()
    }

    private fun startForegroundAlarm(task: String): Boolean {
        val notif = buildNotification(task)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                // Always start with MEDIA_PLAYBACK first (allowed from AlarmManager background launch on Android 14+).
                try {
                    if (hasMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startForeground(
                            NOTIFICATION_ID,
                            notif,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                    }
                } catch (_: SecurityException) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                }
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            ReminderDebugLog.append(this, "wakeup:start_fg_failed err=${e.javaClass.simpleName}")
            false
        }
    }

    private fun launchFullScreenActivity() {
        try {
            startActivity(Intent(this, WakeUpActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
        } catch (e: Exception) {
            Log.w(TAG, "Direct WakeUpActivity launch skipped: ${e.message}")
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        try {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron:WakeUpCpu").apply {
                setReferenceCounted(false)
                acquire(MAX_DURATION_MS + 30_000L)
            }
        } catch (_: Exception) {}
        try {
            @Suppress("DEPRECATION")
            screenLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "Ultron:WakeUpScreen"
            ).apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (screenLock?.isHeld == true) screenLock?.release() } catch (_: Exception) {}
        wakeLock = null
        screenLock = null
    }

    private fun currentRampTargetPct(): Int {
        val elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceIn(0L, RAMP_DURATION_MS)
        return (MIN_ALARM_VOL_PCT + (elapsedMs * (100 - MIN_ALARM_VOL_PCT) / RAMP_DURATION_MS).toInt())
            .coerceIn(MIN_ALARM_VOL_PCT, 100)
    }

    private fun saveAndSetAlarmVolume(pct: Int) {
        val am = audioManager ?: return
        try {
            maxAlarmVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
            if (originalAlarmVol < 0) {
                originalAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val clampedPct = pct.coerceIn(MIN_ALARM_VOL_PCT, 100)
            currentRampPct = clampedPct
            val target = Math.ceil((maxAlarmVol * clampedPct) / 100.0).toInt().coerceIn(1, maxAlarmVol)
            am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            volumePercent = ((target * 100f) / maxAlarmVol).toInt().coerceIn(MIN_ALARM_VOL_PCT, 100)
        } catch (e: Exception) {
            Log.w(TAG, "Could not adjust STREAM_ALARM volume: ${e.message}")
        }
    }

    private fun startVolumeRamp() {
        stopVolumeRamp()
        saveAndSetAlarmVolume(MIN_ALARM_VOL_PCT)
        val r = object : Runnable {
            override fun run() {
                if (!active || finishing) return
                val targetPct = currentRampTargetPct()
                saveAndSetAlarmVolume(targetPct)
                if (!alarmDucked) {
                    try { alarmPlayer?.setVolume(VOL_TONE_LOUD, VOL_TONE_LOUD) } catch (_: Exception) {}
                }
                if (targetPct < 100) {
                    mainHandler.postDelayed(this, RAMP_TICK_MS)
                } else {
                    rampRunnable = null
                }
            }
        }
        rampRunnable = r
        mainHandler.postDelayed(r, RAMP_TICK_MS)
    }

    private fun stopVolumeRamp() {
        rampRunnable?.let { mainHandler.removeCallbacks(it) }
        rampRunnable = null
    }

    private fun restoreAlarmVolume() {
        stopVolumeRamp()
        val am = audioManager ?: return
        if (originalAlarmVol >= 0) {
            try {
                am.setStreamVolume(AudioManager.STREAM_ALARM, originalAlarmVol, 0)
            } catch (_: Exception) {}
            originalAlarmVol = -1
        }
    }

    private fun vibratePulse() {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 200, 300), -1))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(longArrayOf(0, 300, 200, 300), -1)
                }
            }
        } catch (_: Exception) {}
    }

    private fun beginWakeUp(id: Int, task: String) {
        alarmId = id
        currentTask = task
        active = true
        finishing = false
        cycle = 0
        lastHeard = ""
        elapsedSeconds = 0
        alarmDucked = false
        listenLoopCount = 0
        offlineVoiceError = ""
        offlineVoiceDetail = ""
        lastRecognizerError = ""
        ttsSpeaking = false
        userSpeakingNow = false
        offlineRecognizerFatal = false
        consecutiveRecErrors = 0
        activeOfflineLang = LANG_PRIMARY
        triedFallbackLang = false
        okPartialConfirmCount = 0
        lastOkPartialAtMs = 0L
        lastLoggedPartial = ""
        currentRampPct = MIN_ALARM_VOL_PCT
        startedAtMs = System.currentTimeMillis()
        statusLabel = "Starting offline alarm voice ($LANG_PRIMARY)..."
        currentLine = WAKE_LINES_ML.first()

        if (!startForegroundAlarm(task)) {
            active = false
            stopSelf()
            return
        }

        // Pause Vosk wake listener so we own the microphone cleanly without conflicts.
        wakeServiceWasRunning = WakeWordService.running && WakeWordService.enabled
        if (wakeServiceWasRunning) {
            WakeWordService.pause(this)
        }

        acquireLocks()
        startVolumeRamp()
        launchFullScreenActivity()
        vibratePulse()

        ReminderDebugLog.append(this, "wakeup:started id=$id task=\"$task\" vol=${volumePercent}% origVol=$originalAlarmVol mode=offline_only")
        LocalActivityLog.append(this, "wakeup_start", "id=$id task=\"$task\" vol=${volumePercent}% mode=offline_only")

        // Safety timer: max 10 minutes of talking/ringing -> auto-stop & log "no response".
        val safety = Runnable {
            if (!finishing) {
                ReminderDebugLog.append(this, "wakeup:auto_stop id=$alarmId reason=no_response")
                LocalActivityLog.append(this, "wakeup_timeout", "no response after 10 min task=\"$currentTask\"")
                LockedChatHistory.append(this, "wakeup-miss-$alarmId", "ultron", "⏰ വേക്കപ്പ് അലാം നഷ്ടമായി: $currentTask (10 മിനിറ്റ് മറുപടിയില്ല)")
                postMissedNotification()
                finishWakeUp(reason = "no_response", spokenWrap = "", snooze = false)
            }
        }
        safetyRunnable = safety
        mainHandler.postDelayed(safety, MAX_DURATION_MS)

        // Elapsed seconds updater for UI.
        val ticker = object : Runnable {
            override fun run() {
                if (!active || finishing) return
                elapsedSeconds = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceAtLeast(0)
                mainHandler.postDelayed(this, 1000L)
            }
        }
        elapsedRunnable = ticker
        mainHandler.post(ticker)

        // Start alarm tone (full current ramp level = 50% -> 100% over 30s) + strictly on-device English recognizer IMMEDIATELY.
        playAlarmToneBurst()
        startOfflineRecognizer()

        // Initialize TTS routed to AudioAttributes.USAGE_ALARM (bypasses silent / DND!).
        initAlarmTts()

        // Kick off first spoken line after a brief offline-listening window.
        val firstTts = Runnable {
            firstTtsRunnable = null
            if (!finishing && active) {
                if (ttsReady && tts != null) speakNextLine() else beginGapListenAndTone()
            }
        }
        firstTtsRunnable = firstTts
        mainHandler.postDelayed(firstTts, FIRST_TTS_DELAY_MS)
    }

    private fun initAlarmTts() {
        try {
            tts = TextToSpeech(applicationContext) { status ->
                mainHandler.post {
                    if (finishing || !active) return@post
                    val t = tts
                    if (status == TextToSpeech.SUCCESS && t != null) {
                        val attrs = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                        t.setAudioAttributes(attrs)
                        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                mainHandler.post {
                                    if (utteranceId == "wakeup_wrap") {
                                        statusLabel = "Stopping..."
                                    } else {
                                        statusLabel = "Speaking..."
                                    }
                                }
                            }
                            override fun onDone(utteranceId: String?) {
                                mainHandler.post {
                                    clearTtsWatchdog()
                                    ttsSpeaking = false
                                    if (utteranceId == "wakeup_wrap") {
                                        completeShutdown()
                                    } else if (!finishing && active) {
                                        beginGapListenAndTone()
                                    }
                                }
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                mainHandler.post {
                                    clearTtsWatchdog()
                                    ttsSpeaking = false
                                    if (utteranceId == "wakeup_wrap") completeShutdown()
                                    else if (!finishing && active) beginGapListenAndTone()
                                }
                            }
                            override fun onError(utteranceId: String?, errorCode: Int) {
                                mainHandler.post {
                                    clearTtsWatchdog()
                                    ttsSpeaking = false
                                    if (utteranceId == "wakeup_wrap") completeShutdown()
                                    else if (!finishing && active) beginGapListenAndTone()
                                }
                            }
                        })
                        ttsReady = true
                        updateOfflineTtsStatus(t)
                        ReminderDebugLog.append(
                            this,
                            "wakeup:tts_ready offlineMl=$offlineTtsReady${if (offlineTtsVoice.isNotEmpty()) "($offlineTtsVoice)" else ""}"
                        )
                        applyMalayalamLanguage(t)
                    } else {
                        Log.w(TAG, "Alarm TTS init failed status=$status; continuing with alarm tone + offline voice")
                        ttsReady = false
                        offlineTtsReady = false
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Alarm TTS exception: ${e.message}")
            ttsReady = false
            offlineTtsReady = false
        }
    }

    private fun applyMalayalamLanguage(t: TextToSpeech) {
        val r = t.setLanguage(MALAYALAM_LOCALE)
        if (r < TextToSpeech.LANG_AVAILABLE || t.voice?.locale?.language?.equals("ml", ignoreCase = true) != true) {
            val mlVoice = findMalayalamVoice(t)
            if (mlVoice != null) {
                t.setVoice(mlVoice)
            }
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

    private fun buildNextLine(): String {
        val base = WAKE_LINES_ML[cycle % WAKE_LINES_ML.size]
        val custom = currentTask.trim()
        val isGeneric = custom.isEmpty() ||
            custom.equals("Wake-up Alarm", ignoreCase = true) ||
            custom.equals("wake up", ignoreCase = true) ||
            custom.equals("ഓർമ്മിപ്പിക്കൽ", ignoreCase = true) ||
            custom.equals("ഉണർത്തൽ", ignoreCase = true)
        return if (!isGeneric && (cycle == 0 || cycle % 3 == 0)) {
            "$custom! $base"
        } else {
            base
        }
    }

    private fun speakNextLine() {
        if (finishing || !active) return
        // If user is actively speaking right now, give them 1.5s to finish before talking over them.
        if (userSpeakingNow) {
            clearGapTimers()
            val retry = Runnable {
                gapEndRunnable = null
                if (!finishing && active) speakNextLine()
            }
            gapEndRunnable = retry
            mainHandler.postDelayed(retry, 1_500L)
            return
        }

        // Pause recognizer while TTS speaks so alarm voice never triggers itself.
        ttsSpeaking = true
        stopOfflineRecognizer()
        stopAlarmTone()

        // Follow smooth 50% -> 100% 30-second ramp (never below 50%).
        saveAndSetAlarmVolume(currentRampTargetPct())

        val line = buildNextLine()
        currentLine = line
        cycle += 1
        statusLabel = "Speaking (#$cycle)..."
        vibratePulse()

        val t = tts
        if (ttsReady && t != null) {
            val isMl = ManglishDisplay.isMalayalamOrManglish(line)
            val ttsText = if (isMl) {
                applyMalayalamLanguage(t)
                ManglishDisplay.toSpeechMalayalam(line)
            } else {
                t.setLanguage(Locale.US)
                line
            }
            val res = t.speak(ttsText, TextToSpeech.QUEUE_FLUSH, null, "wakeup_line_$cycle")
            if (res == TextToSpeech.ERROR) {
                ttsSpeaking = false
                beginGapListenAndTone()
                return
            }
            clearTtsWatchdog()
            val wd = Runnable {
                if (!finishing && active) {
                    ttsSpeaking = false
                    beginGapListenAndTone()
                }
            }
            ttsWatchdogRunnable = wd
            mainHandler.postDelayed(wd, 14_000L)
        } else {
            ttsSpeaking = false
            beginGapListenAndTone()
        }
    }

    private fun beginGapListenAndTone() {
        if (finishing || !active) return
        ttsSpeaking = false
        speechHeardThisGap = false
        userSpeakingNow = false
        statusLabel = if (offlineVoiceError.isNotBlank()) {
            "Offline voice unavailable"
        } else {
            "Listening offline ($activeOfflineLang)..."
        }

        // Play alarm tone loud briefly, then duck it so offline mic hears the user clearly.
        playAlarmToneBurst()
        if (!offlineRecognizerFatal) {
            startOfflineRecognizer()
        }

        clearGapTimers()
        val next = Runnable {
            gapEndRunnable = null
            if (!finishing && active) {
                if (userSpeakingNow) {
                    // Defer next spoken line briefly while user finishes speaking.
                    val defer = Runnable {
                        gapEndRunnable = null
                        if (!finishing && active) speakNextLine()
                    }
                    gapEndRunnable = defer
                    mainHandler.postDelayed(defer, 2_000L)
                } else {
                    speakNextLine()
                }
            }
        }
        gapEndRunnable = next
        mainHandler.postDelayed(next, GAP_LISTEN_MS)
    }

    private fun restoreDuckVolume() {
        unduckRunnable?.let { mainHandler.removeCallbacks(it) }
        unduckRunnable = null
        alarmDucked = false
        if (!finishing && active) {
            saveAndSetAlarmVolume(currentRampTargetPct())
            try {
                alarmPlayer?.setVolume(VOL_TONE_LOUD, VOL_TONE_LOUD)
            } catch (_: Exception) {}
        }
    }

    private fun duckAlarmTone(level: Float = VOL_TONE_SPEECH, autoRestoreMs: Long = DUCK_RESTORE_MS) {
        try {
            alarmPlayer?.setVolume(level, level)
            alarmDucked = true
        } catch (_: Exception) {}
        unduckRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            unduckRunnable = null
            if (!finishing && active && !userSpeakingNow) {
                restoreDuckVolume()
            }
        }
        unduckRunnable = r
        mainHandler.postDelayed(r, autoRestoreMs)
    }

    private fun playAlarmToneBurst() {
        stopAlarmTone()
        alarmDucked = false
        saveAndSetAlarmVolume(currentRampTargetPct())
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: return
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@WakeUpService, uri)
                isLooping = true
                // Start immediately at full gain of current STREAM_ALARM ramp level (50% -> 100%).
                setVolume(VOL_TONE_LOUD, VOL_TONE_LOUD)
                prepare()
                start()
            }
            alarmPlayer = mp
            val duck = Runnable {
                toneDuckRunnable = null
                if (!finishing && active) {
                    duckAlarmTone(VOL_TONE_DUCKED, autoRestoreMs = DUCK_RESTORE_MS)
                }
            }
            toneDuckRunnable = duck
            mainHandler.postDelayed(duck, TONE_LOUD_MS)
        } catch (e: Exception) {
            Log.w(TAG, "Alarm tone burst failed: ${e.message}")
        }
    }

    private fun stopAlarmTone() {
        toneDuckRunnable?.let { mainHandler.removeCallbacks(it) }
        toneDuckRunnable = null
        unduckRunnable?.let { mainHandler.removeCallbacks(it) }
        unduckRunnable = null
        toneStopRunnable?.let { mainHandler.removeCallbacks(it) }
        toneStopRunnable = null
        alarmDucked = false
        try {
            alarmPlayer?.stop()
            alarmPlayer?.release()
        } catch (_: Exception) {}
        alarmPlayer = null
    }

    private fun markOfflineUnavailable(detail: String) {
        offlineRecognizerFatal = true
        offlineVoiceReady = false
        offlineVoiceError = OFFLINE_UNAVAILABLE_MSG
        offlineVoiceDetail = detail
        lastRecognizerError = detail
        statusLabel = "Offline voice unavailable"
        stopOfflineRecognizer()
        Log.e(TAG, "Offline alarm voice unavailable: $detail")
        ReminderDebugLog.append(this, "wakeup:offline_unavailable $detail")
        LocalActivityLog.append(this, "wakeup_offline_unavailable", detail)
    }

    private fun scheduleRecognizerRestart(delayMs: Long) {
        recRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        recRestartRunnable = null
        if (finishing || !active || ttsSpeaking || offlineRecognizerFatal) return
        val r = Runnable {
            recRestartRunnable = null
            if (!finishing && active && !ttsSpeaking && !offlineRecognizerFatal) {
                startOfflineRecognizer()
            }
        }
        recRestartRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    /**
     * Strictly on-device English speech recognition ONLY (en-IN primary, en-US fallback).
     * NEVER falls back to cloud createSpeechRecognizer() and never uses Vosk.
     */
    private fun startOfflineRecognizer() {
        if (finishing || !active || ttsSpeaking || offlineRecognizerFatal) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            markOfflineUnavailable("Android 12+ required (SDK ${Build.VERSION.SDK_INT})")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            markOfflineUnavailable("RECORD_AUDIO permission not granted")
            return
        }
        val onDeviceAvail = try {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        } catch (e: Exception) {
            markOfflineUnavailable("isOnDeviceRecognitionAvailable threw ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        if (!onDeviceAvail) {
            markOfflineUnavailable("isOnDeviceRecognitionAvailable() returned false")
            return
        }

        stopOfflineRecognizer()
        val langNow = activeOfflineLang
        try {
            val rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            recognizer = rec
            offlineVoiceReady = true
            listenLoopCount += 1
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!finishing && active && !ttsSpeaking) {
                        statusLabel = if (alarmDucked) "Listening offline ($langNow) · Ducked #$listenLoopCount" else "Listening offline ($langNow) #$listenLoopCount"
                    }
                }
                override fun onBeginningOfSpeech() {
                    if (finishing || !active) return
                    userSpeakingNow = true
                    speechHeardThisGap = true
                    // Duck alarm immediately so mic hears the command clearly (never stop alarm before match).
                    duckAlarmTone(VOL_TONE_SPEECH)
                    statusLabel = "Ducked — hearing you ($langNow)..."
                }
                override fun onRmsChanged(rmsdB: Float) {
                    if (!finishing && active && !ttsSpeaking && rmsdB >= 7.0f && !alarmDucked) {
                        duckAlarmTone(VOL_TONE_SPEECH)
                    }
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    userSpeakingNow = false
                    restoreDuckVolume()
                }
                override fun onError(error: Int) {
                    userSpeakingNow = false
                    if (finishing || !active || ttsSpeaking) return
                    restoreDuckVolume()
                    val errName = recognizerErrorName(error)
                    lastRecognizerError = "$errName [$langNow]"
                    Log.w(TAG, "Offline alarm recognizer error: $errName lang=$langNow (loop #$listenLoopCount)")

                    when (error) {
                        12, // ERROR_LANGUAGE_NOT_SUPPORTED
                        13 -> { // ERROR_LANGUAGE_UNAVAILABLE
                            if (!triedFallbackLang && activeOfflineLang == LANG_PRIMARY) {
                                triedFallbackLang = true
                                activeOfflineLang = LANG_FALLBACK
                                ReminderDebugLog.append(this@WakeUpService, "wakeup:lang_fallback en-IN->en-US err=$errName")
                                scheduleRecognizerRestart(RECOVER_DELAY_MS)
                            } else {
                                markOfflineUnavailable("$errName [$langNow]")
                            }
                        }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            markOfflineUnavailable(errName)
                        }
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            consecutiveRecErrors = 0
                            // Silence is normal — loop cleanly without dying.
                            scheduleRecognizerRestart(RECOVER_DELAY_MS)
                        }
                        else -> {
                            consecutiveRecErrors += 1
                            if (consecutiveRecErrors <= 3 || consecutiveRecErrors % 5 == 0) {
                                ReminderDebugLog.append(this@WakeUpService, "wakeup:rec_err=$errName lang=$langNow retry=#$consecutiveRecErrors")
                            }
                            val backoff = when {
                                consecutiveRecErrors >= 8 -> HARDWARE_DELAY_MS
                                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                                    error == SpeechRecognizer.ERROR_CLIENT ||
                                    error == SpeechRecognizer.ERROR_AUDIO -> BUSY_DELAY_MS
                                else -> RECOVER_DELAY_MS
                            }
                            scheduleRecognizerRestart(backoff)
                        }
                    }
                }
                override fun onResults(results: Bundle?) {
                    userSpeakingNow = false
                    consecutiveRecErrors = 0
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val matched = handleHeard(list, isFinal = true)
                    if (!matched && !finishing && active && !ttsSpeaking) {
                        // Return to current ramp volume and keep listening until Stop or Snooze matches.
                        restoreDuckVolume()
                        scheduleRecognizerRestart(RECOVER_DELAY_MS)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    if (list.isNotEmpty()) {
                        handleHeard(list, isFinal = false)
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            rec.startListening(buildOfflineIntent(langNow))
        } catch (e: Exception) {
            markOfflineUnavailable("createOnDeviceSpeechRecognizer failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * English offline limited vocabulary matching with fuzzy ASR variants:
     * - SNOOZE ("snooze", "snooze 5 minutes", "five minutes") -> always 5 minutes, partial or final.
     * - STOP fast ("I am awake", "I'm awake", "awake", "okay", "morning", "good morning", "stop") -> partial or final.
     * - Short "ok" / "o k" -> ONLY final result OR repeated/confirmed partial to avoid false stop from alarm tone.
     * Every heard text is logged to ReminderDebugLog for Settings debug inspection.
     */
    private fun handleHeard(candidates: List<String>, isFinal: Boolean): Boolean {
        if (finishing || !active) return false
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return false
        val primary = cleaned.first()
        lastHeard = primary

        val joined = cleaned.joinToString(" | ")
        if (isFinal) {
            lastLoggedPartial = ""
            ReminderDebugLog.append(this, "wakeup:heard [final] \"$joined\"")
        } else if (joined != lastLoggedPartial) {
            lastLoggedPartial = joined
            ReminderDebugLog.append(this, "wakeup:heard [partial] \"$joined\"")
        }

        val normalizedList = cleaned.map { normalizeCommandText(it) }.filter { it.isNotEmpty() }

        // 1. SNOOZE (immediate on partial or final, always 5 minutes).
        for (i in normalizedList.indices) {
            val norm = normalizedList[i]
            if (SNOOZE_RE.containsMatchIn(norm)) {
                val rawHit = cleaned[i]
                ReminderDebugLog.append(this, "wakeup:voice_cmd=SNOOZE (${if (isFinal) "final" else "partial"}) text=\"$rawHit\"")
                finishWakeUp(
                    reason = "voice_snooze:\"$rawHit\"",
                    spokenWrap = "ശരി, 5 മിനിറ്റ് കഴിഞ്ഞ് വീണ്ടും വിളിക്കാം.",
                    snooze = true
                )
                return true
            }
        }

        // 2. FAST STOP words (immediate on partial or final).
        for (i in normalizedList.indices) {
            val norm = normalizedList[i]
            if (STOP_FAST_RE.containsMatchIn(norm)) {
                val rawHit = cleaned[i]
                ReminderDebugLog.append(this, "wakeup:voice_cmd=STOP (${if (isFinal) "final" else "partial"}) text=\"$rawHit\"")
                finishWakeUp(
                    reason = "voice_stop:\"$rawHit\"",
                    spokenWrap = "Good morning! നീ എഴുന്നേറ്റല്ലോ. അലാം നിർത്തി, ഒരു നല്ല ദിവസം ആശംസിക്കുന്നു!",
                    snooze = false
                )
                return true
            }
        }

        // 3. Short "ok" / "o k" — final result OR repeated/confirmed partial only.
        val okHitIndex = normalizedList.indexOfFirst { OK_SHORT_RE.containsMatchIn(it) }
        if (okHitIndex >= 0) {
            val rawHit = cleaned[okHitIndex]
            val nowMs = System.currentTimeMillis()
            if (isFinal) {
                ReminderDebugLog.append(this, "wakeup:voice_cmd=STOP_OK (final) text=\"$rawHit\"")
                finishWakeUp(
                    reason = "voice_stop_ok:\"$rawHit\"",
                    spokenWrap = "Good morning! നീ എഴുന്നേറ്റല്ലോ. അലാം നിർത്തി, ഒരു നല്ല ദിവസം ആശംസിക്കുന്നു!",
                    snooze = false
                )
                return true
            } else {
                if (nowMs - lastOkPartialAtMs > OK_CONFIRM_WINDOW_MS) {
                    okPartialConfirmCount = 0
                }
                okPartialConfirmCount += 1
                lastOkPartialAtMs = nowMs
                if (okPartialConfirmCount >= 2) {
                    ReminderDebugLog.append(this, "wakeup:voice_cmd=STOP_OK (partial_confirmed#$okPartialConfirmCount) text=\"$rawHit\"")
                    finishWakeUp(
                        reason = "voice_stop_ok_confirmed:\"$rawHit\"",
                        spokenWrap = "Good morning! നീ എഴുന്നേറ്റല്ലോ. അലാം നിർത്തി, ഒരു നല്ല ദിവസം ആശംസിക്കുന്നു!",
                        snooze = false
                    )
                    return true
                }
                ReminderDebugLog.append(this, "wakeup:ok_wait partial#$okPartialConfirmCount text=\"$rawHit\"")
                statusLabel = "Heard \"ok\" — repeat or finish..."
                return false
            }
        } else {
            okPartialConfirmCount = 0
            lastOkPartialAtMs = 0L
        }

        Log.d(TAG, "Offline alarm ignored non-command: \"$primary\"")
        return false
    }

    private fun stopOfflineRecognizer() {
        recRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        recRestartRunnable = null
        userSpeakingNow = false
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    private fun clearGapTimers() {
        firstTtsRunnable?.let { mainHandler.removeCallbacks(it) }
        firstTtsRunnable = null
        gapEndRunnable?.let { mainHandler.removeCallbacks(it) }
        gapEndRunnable = null
        loopRunnable?.let { mainHandler.removeCallbacks(it) }
        loopRunnable = null
    }

    private fun clearTtsWatchdog() {
        ttsWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        ttsWatchdogRunnable = null
    }

    private fun postMissedNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val openPi = PendingIntent.getActivity(
            this,
            7009,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, MISSED_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Missed wake-up alarm")
            .setContentText("$currentTask — no response after 10 minutes.")
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        nm.notify(MISSED_NOTIFICATION_ID, n)
    }

    private fun finishWakeUp(reason: String, spokenWrap: String, snooze: Boolean) {
        if (finishing) return
        finishing = true
        clearGapTimers()
        clearTtsWatchdog()
        stopVolumeRamp()
        safetyRunnable?.let { mainHandler.removeCallbacks(it) }
        safetyRunnable = null
        elapsedRunnable?.let { mainHandler.removeCallbacks(it) }
        elapsedRunnable = null
        stopAlarmTone()
        stopOfflineRecognizer()

        if (snooze) {
            val snoozeAt = System.currentTimeMillis() + SNOOZE_MS
            val clock = SimpleDateFormat("dd MMM, h:mm a", Locale.US).format(Date(snoozeAt))
            val scheduledId = LocalCommandRouter.scheduleExactReminder(
                this,
                LocalCommandRouter.ParsedReminder(
                    triggerAtMs = snoozeAt,
                    task = currentTask.ifBlank { "Wake-up Alarm" },
                    speechText = currentTask.ifBlank { "Wake-up Alarm" },
                    confirmReply = "$SNOOZED_MSG ($clock)",
                    isRelative = true,
                    mode = LocalCommandRouter.MODE_WAKEUP
                )
            )
            statusLabel = SNOOZED_MSG
            currentLine = SNOOZED_MSG
            mainHandler.post {
                try {
                    Toast.makeText(applicationContext, SNOOZED_MSG, Toast.LENGTH_LONG).show()
                } catch (_: Exception) {}
            }
            val log = "wakeup:snooze id=$scheduledId until=$clock reason=$reason"
            ReminderDebugLog.append(this, log)
            LocalActivityLog.append(this, "wakeup_snooze", log)
            LockedChatHistory.append(this, "wakeup-snooze-$alarmId-${System.currentTimeMillis()}", "ultron", "⏰ $SNOOZED_MSG ($clock വരെ).")
        } else {
            val log = "wakeup:stopped id=$alarmId reason=$reason elapsed=${elapsedSeconds}s"
            ReminderDebugLog.append(this, log)
            LocalActivityLog.append(this, "wakeup_stop", log)
            if (reason != "no_response") {
                LockedChatHistory.append(this, "wakeup-done-$alarmId-${System.currentTimeMillis()}", "ultron", "⏰ വേക്കപ്പ് അലാം നിർത്തി ($reason).")
            }
        }

        val t = tts
        if (spokenWrap.isNotBlank() && ttsReady && t != null) {
            statusLabel = if (snooze) SNOOZED_MSG else "Good morning!"
            currentLine = if (snooze) SNOOZED_MSG else spokenWrap
            val isMl = ManglishDisplay.isMalayalamOrManglish(spokenWrap)
            val wrapSpeech = if (isMl) {
                applyMalayalamLanguage(t)
                ManglishDisplay.toSpeechMalayalam(spokenWrap)
            } else {
                t.setLanguage(Locale.US)
                spokenWrap
            }
            val res = t.speak(wrapSpeech, TextToSpeech.QUEUE_FLUSH, null, "wakeup_wrap")
            if (res == TextToSpeech.SUCCESS) {
                mainHandler.postDelayed({ completeShutdown() }, 6_000L)
                return
            }
        }
        completeShutdown()
    }

    private fun completeShutdown() {
        if (!active && finishing) return
        active = false
        clearGapTimers()
        clearTtsWatchdog()
        stopAlarmTone()
        stopOfflineRecognizer()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
        ttsSpeaking = false
        restoreAlarmVolume()
        releaseLocks()
        if (wakeServiceWasRunning) {
            wakeServiceWasRunning = false
            WakeWordService.resume(this)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        clearGapTimers()
        clearTtsWatchdog()
        safetyRunnable?.let { mainHandler.removeCallbacks(it) }
        elapsedRunnable?.let { mainHandler.removeCallbacks(it) }
        stopAlarmTone()
        stopOfflineRecognizer()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        restoreAlarmVolume()
        releaseLocks()
        active = false
        super.onDestroy()
    }
}

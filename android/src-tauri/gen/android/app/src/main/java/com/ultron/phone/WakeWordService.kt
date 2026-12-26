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
        private const val ACTION_REMINDER_SPEAK = "com.ultron.phone.WAKE_REMINDER_SPEAK"
        private const val EXTRA_LANG = "lang"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_REMINDER_ID = "reminder_id"
        private const val EXTRA_REMINDER_TASK = "reminder_task"
        private const val EXTRA_REMINDER_SPEECH = "reminder_speech"

        private const val VOSK_SAMPLE_RATE = 16000.0f
        private const val VOSK_MODEL_NAME = "vosk-model-small-en-us-0.15"
        private const val VOSK_MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        private const val VOSK_RESTART_MS = 1_000L
        private const val COMMAND_START_DELAY_MS = 250L
        private const val POST_TTS_COOLDOWN_MS = 800L
        private const val HANDOFF_RESUME_MS = 300L
        private const val COMMAND_WATCHDOG_MS = 10_000L
        private const val WAKE_NO_COMMAND_TIMEOUT_MS = 3_000L
        private const val SPEECH_GAP_RESET_MS = 900L
        private const val PARTIAL_WAKE_DEBOUNCE_MS = 450L
        private const val TTS_SAFETY_TIMEOUT_MS = 30_000L
        private const val PREF_SENSITIVITY = "wake_sensitivity"
        private const val PREF_CALIBRATED_THRESHOLD = "calibrated_threshold"
        // Temporarily disabled per diagnostics: keep ONLY score threshold active.
        private const val ENABLE_CONTEXT_REJECTS = false

        data class SensitivityConfig(
            val level: String,
            val threshold: Double,
            val maxContinuousMs: Long,
            val maxBeforeReal: Int,
            val maxBeforeTotal: Int,
            val maxAfterUnk: Int,
            val maxAfterReal: Int,
        )

        fun normalizeSensitivity(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "low", "1" -> "low"
            "high", "3" -> "high"
            else -> "medium"
        }

        fun sensitivityConfig(level: String): SensitivityConfig = when (normalizeSensitivity(level)) {
            "low" -> SensitivityConfig(
                level = "low",
                threshold = 0.88,
                maxContinuousMs = 1_800L,
                maxBeforeReal = 0,
                maxBeforeTotal = 0,
                maxAfterUnk = 1,
                maxAfterReal = 5,
            )
            "high" -> SensitivityConfig(
                level = "high",
                threshold = 0.50,
                maxContinuousMs = 2_800L,
                maxBeforeReal = 1,
                maxBeforeTotal = 2,
                maxAfterUnk = 2,
                maxAfterReal = 10,
            )
            else -> SensitivityConfig(
                level = "medium",
                threshold = 0.72,
                maxContinuousMs = 2_000L,
                maxBeforeReal = 0,
                maxBeforeTotal = 1,
                maxAfterUnk = 1,
                maxAfterReal = 8,
            )
        }

        private val LEADING_FILLER_WORDS: Set<String> = setOf("hey", "ok", "okay")

        enum class WakeState(val short: String, val label: String) {
            OFF("OFF", "Off"),
            WAKE_LISTENING("WAKE", "Listening for Ultron / Friday / Vision"),
            COMMAND("COMMAND", "Listening..."),
            SPEAKING("SPEAKING", "Speaking..."),
        }

        sealed class OneShotOutcome {
            data class WakeOnly(val alias: String) : OneShotOutcome()
            data class OneShot(val alias: String, val command: String) : OneShotOutcome()
            data class Fallback(val alias: String, val trailing: String, val reason: String) : OneShotOutcome()
        }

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

        // Phrases allowed to trigger one-shot trailing commands in one breath.
        // Keep in sync with ONESHOT_PREFIXES in frontend/src/lib/wakeWord.ts.
        // Bare single words like "friday", "vision", "jarvis" stay whole-utterance only.
        val ONESHOT_PREFIXES: List<String> = listOf(
            "hey friday",
            "hey vision",
            "hey jarvis",
            "hey jar vis",
            "hey char vis",
            "hey jervis",
            "ultron one",
            "altron one",
            "ultra run",
            "ultra one",
            "ultra on",
            "ul tron",
            "all tron",
            "al tron",
            "ol tron",
            "el tron",
            "alt ron",
            "ultron",
            "ultran",
            "altron",
            "oltron",
            "eltron",
            "alltron",
            "iltron",
            "argon",
            "our group",
            "our gun",
            "our drone",
            "our trunk",
            "our chrome",
            "our prone",
        ).sortedByDescending { it.length }

        private val ONESHOT_PREFIX_REGEXES: List<Pair<String, Regex>> = ONESHOT_PREFIXES.map { prefix ->
            val pattern = prefix.trim().split(Regex("\\s+")).joinToString("\\s+") { word ->
                word.split(Regex("['’`´]")).joinToString("['’`´]?") { Regex.escape(it) }
            }
            val re = Regex("^$pattern(?=[\\s,.!?;:…—–।-]+)(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            prefix to re
        }

        private val FILLER_ONLY_RE = Regex("^(?:uh+|um+|er+|ah+|eh+|hmm+|hm+|oh+|a|i|the|to|and|or)$", RegexOption.IGNORE_CASE)
        private val UNK_TOKEN_RE = Regex("\\[unk\\]|\\bunk\\b", RegexOption.IGNORE_CASE)
        private val CLEAR_CHAR_RE = Regex("[a-z0-9\\u0d00-\\u0d7f]", RegexOption.IGNORE_CASE)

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
        @Volatile private var postTtsCooldownRunnable: Runnable? = null
        @Volatile private var commandWatchdogRunnable: Runnable? = null
        @Volatile var onCommandWatchdog: (() -> Unit)? = null
        private val stateHistory = ArrayDeque<String>()
        private val stateLock = Any()

        @Volatile var enabled: Boolean = false
        @Volatile var running: Boolean = false
        @Volatile var paused: Boolean = false
        @Volatile var appInForeground: Boolean = false
        @Volatile var wakeState: String = WakeState.OFF.name
        @Volatile var stateTrace: String = ""
        @Volatile var wakeOneShot: Boolean = false
        @Volatile var oneShotLog: String = ""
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
        @Volatile var wakeSensitivity: String = "medium"
        @Volatile var calibratedThreshold: Double = -1.0
        @Volatile var lastScoreLog: String = ""

        // Calibration session state (shared with VoicePlugin status polling).
        @Volatile var calibrationMode: String = "off" // off | ultron | noise
        val calUltronScores: MutableList<Double> = mutableListOf()
        val calUltronWords: MutableList<String> = mutableListOf()
        @Volatile var calNoiseMaxScore: Double = 0.0
        @Volatile var calNoiseMaxWord: String = ""
        @Volatile var calNoiseHits: Int = 0
        @Volatile var calLastEvent: String = ""
        @Volatile var calStartedAtMs: Long = 0L
        private val calLock = Any()

        fun activeThreshold(): Double =
            if (calibratedThreshold in 0.01..0.99) calibratedThreshold
            else sensitivityConfig(wakeSensitivity).threshold

        fun loadSensitivity(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = prefs.getString(PREF_SENSITIVITY, "medium")
            val norm = normalizeSensitivity(saved)
            wakeSensitivity = norm
            val cal = prefs.getFloat(PREF_CALIBRATED_THRESHOLD, -1f).toDouble()
            calibratedThreshold = if (cal in 0.01..0.99) cal else -1.0
            val thr = activeThreshold()
            Log.i(TAG, "wake:sens=$norm threshold=${"%.2f".format(Locale.US, thr)} calibrated=${calibratedThreshold > 0.0}")
            return norm
        }

        fun setSensitivity(context: Context, raw: String): String {
            val norm = normalizeSensitivity(raw)
            wakeSensitivity = norm
            // Moving the sensitivity slider switches cleanly back to that preset threshold.
            calibratedThreshold = -1.0
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_SENSITIVITY, norm)
                .remove(PREF_CALIBRATED_THRESHOLD)
                .commit()
            val thr = sensitivityConfig(norm).threshold
            val line = "wake:sens=$norm threshold=${"%.2f".format(Locale.US, thr)}"
            lastScoreLog = line
            ReminderDebugLog.append(context, line)
            Log.i(TAG, line)
            return norm
        }

        @Volatile private var calStartedTempService: Boolean = false

        fun startCalibration(context: Context, mode: String) {
            val clean = when (mode.trim().lowercase(Locale.ROOT)) {
                "ultron" -> "ultron"
                "noise" -> "noise"
                else -> "off"
            }
            val wasOff = !enabled && !running
            synchronized(calLock) {
                if (clean == "ultron") {
                    calUltronScores.clear()
                    calUltronWords.clear()
                    calNoiseMaxScore = 0.0
                    calNoiseMaxWord = ""
                    calNoiseHits = 0
                } else if (clean == "noise") {
                    calNoiseMaxScore = 0.0
                    calNoiseMaxWord = ""
                    calNoiseHits = 0
                }
                if (clean != "off" && calibrationMode == "off") {
                    calStartedTempService = wasOff
                }
                calLastEvent = if (clean == "off") "" else "Listening ($clean)..."
                calStartedAtMs = if (clean == "off") 0L else System.currentTimeMillis()
                calibrationMode = clean
            }
            Log.i(TAG, "wake:calibration_mode=$clean tempService=$calStartedTempService")
            if (clean != "off") {
                paused = false
                val svc = instance
                if (svc != null && running && enabled) {
                    svc.headlessActive = false
                    svc.wakeTriggeredForSession = false
                    svc.stopCommandRecognizer()
                    svc.resumeVoskIfReady()
                } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    // Start Vosk service temporarily (even if wake toggle was OFF) so calibration always hears live audio.
                    enabled = true
                    start(context, preferredLang)
                } else {
                    calLastEvent = "Microphone permission required"
                }
            } else {
                finishCalibrationService(context)
            }
        }

        private fun finishCalibrationService(context: Context) {
            val shouldStopTemp = synchronized(calLock) {
                val s = calStartedTempService
                calStartedTempService = false
                s
            }
            if (shouldStopTemp) {
                stop(context)
            } else {
                val svc = instance
                if (svc != null && enabled) {
                    paused = false
                    svc.headlessActive = false
                    svc.wakeTriggeredForSession = false
                    svc.resumeVoskIfReady()
                }
            }
        }

        fun stopCalibration(context: Context? = null) {
            synchronized(calLock) {
                calibrationMode = "off"
                calStartedAtMs = 0L
            }
            Log.i(TAG, "wake:calibration_mode=off")
            if (context != null) finishCalibrationService(context)
        }

        fun applyCalibrationThreshold(context: Context): Double {
            val (minU, avgU, maxN) = synchronized(calLock) {
                val min = calUltronScores.minOrNull()
                val avg = if (calUltronScores.isNotEmpty()) calUltronScores.average() else null
                Triple(min, avg, calNoiseMaxScore)
            }
            val rawThr = when {
                minU != null && minU > maxN -> (minU + maxN) / 2.0
                avgU != null && avgU > maxN -> (avgU + maxN) / 2.0
                minU != null -> (minU * 0.92).coerceIn(0.30, 0.95)
                else -> sensitivityConfig(wakeSensitivity).threshold
            }
            val thr = (Math.round(rawThr.coerceIn(0.30, 0.98) * 100.0) / 100.0)
            calibratedThreshold = thr
            synchronized(calLock) {
                calibrationMode = "off"
                calStartedAtMs = 0L
            }
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(PREF_CALIBRATED_THRESHOLD, thr.toFloat())
                .commit()
            val minStr = if (minU != null) "%.2f".format(Locale.US, minU) else "n/a"
            val maxStr = "%.2f".format(Locale.US, maxN)
            val line = "wake:calibrated threshold=${"%.2f".format(Locale.US, thr)} ultron_min=$minStr noise_max=$maxStr"
            lastScoreLog = line
            ReminderDebugLog.append(context, line)
            Log.i(TAG, line)
            finishCalibrationService(context)
            return thr
        }

        fun resetCalibration(context: Context): Double {
            synchronized(calLock) {
                calUltronScores.clear()
                calUltronWords.clear()
                calNoiseMaxScore = 0.0
                calNoiseMaxWord = ""
                calNoiseHits = 0
                calLastEvent = ""
                calibrationMode = "off"
                calStartedAtMs = 0L
            }
            calibratedThreshold = -1.0
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(PREF_CALIBRATED_THRESHOLD)
                .commit()
            val thr = activeThreshold()
            val line = "wake:sens=$wakeSensitivity threshold=${"%.2f".format(Locale.US, thr)} (reset)"
            lastScoreLog = line
            ReminderDebugLog.append(context, line)
            Log.i(TAG, line)
            finishCalibrationService(context)
            return thr
        }

        fun calUltronScoresSnapshot(): List<Double> = synchronized(calLock) { calUltronScores.toList() }
        fun calUltronWordsSnapshot(): List<String> = synchronized(calLock) { calUltronWords.toList() }

        @Volatile private var instance: WakeWordService? = null

        fun currentWakeState(): WakeState = try {
            WakeState.valueOf(wakeState)
        } catch (_: Exception) {
            WakeState.OFF
        }

        fun transitionState(next: WakeState, reason: String? = null) {
            val prev: WakeState
            val trace: String
            synchronized(stateLock) {
                prev = currentWakeState()
                wakeState = next.name
                status = when (next) {
                    WakeState.OFF -> "off"
                    WakeState.WAKE_LISTENING -> "listening"
                    WakeState.COMMAND -> "command"
                    WakeState.SPEAKING -> "speaking"
                }
                debugState = next.label
                if (next == WakeState.OFF) {
                    stateHistory.clear()
                    stateTrace = ""
                    return
                }
                if (stateHistory.lastOrNull() != next.short) {
                    stateHistory.addLast(next.short)
                    while (stateHistory.size > 6) stateHistory.removeFirst()
                }
                trace = "state:" + stateHistory.joinToString("->")
                stateTrace = trace
            }
            if (prev != next || !reason.isNullOrBlank()) {
                val suffix = if (!reason.isNullOrBlank()) " ($reason)" else ""
                Log.i(TAG, "state:${prev.short}->${next.short}$suffix [$trace]")
            }
            if (running) {
                val notifText = when (next) {
                    WakeState.WAKE_LISTENING -> "Ultron listening"
                    WakeState.COMMAND -> "Listening..."
                    WakeState.SPEAKING -> "Speaking..."
                    WakeState.OFF -> "Off"
                }
                instance?.updateNotification(notifText)
            }
        }

        fun clearCommandWatchdog() {
            commandWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
            commandWatchdogRunnable = null
        }

        fun cancelPendingResume() {
            postTtsCooldownRunnable?.let { mainHandler.removeCallbacks(it) }
            postTtsCooldownRunnable = null
        }

        fun enterCommand(context: Context? = null) {
            cancelPendingResume()
            clearCommandWatchdog()
            paused = true
            partialText = ""
            speechFired = false
            transitionState(WakeState.COMMAND)

            val appCtx = context?.applicationContext ?: instance?.applicationContext ?: return
            if (!enabled) return
            val watchdog = Runnable {
                commandWatchdogRunnable = null
                if (!enabled) return@Runnable
                if (currentWakeState() == WakeState.COMMAND && !speechFired) {
                    Log.w(TAG, "state:COMMAND->WAKE (watchdog) - >10s with speech:NO")
                    try {
                        onCommandWatchdog?.invoke()
                    } catch (e: Exception) {
                        Log.w(TAG, "onCommandWatchdog callback failed", e)
                    }
                    forceResumeToWake(appCtx, "watchdog", HANDOFF_RESUME_MS)
                }
            }
            commandWatchdogRunnable = watchdog
            mainHandler.postDelayed(watchdog, COMMAND_WATCHDOG_MS)
        }

        fun enterSpeaking() {
            cancelPendingResume()
            clearCommandWatchdog()
            paused = true
            partialText = ""
            transitionState(WakeState.SPEAKING)
        }

        /**
         * Forces COMMAND/SPEAKING -> WAKE_LISTENING and restarts the Vosk wake recognizer.
         * Never self-cancels just because currentWakeState() is COMMAND or SPEAKING; only
         * skipped if a subsequent enterCommand()/enterSpeaking()/stop() explicitly cancels it.
         */
        fun forceResumeToWake(context: Context, reason: String, cooldownMs: Long = HANDOFF_RESUME_MS) {
            cancelPendingResume()
            clearCommandWatchdog()
            if (!enabled) return
            val appCtx = context.applicationContext
            debugState = "Waking..."
            Log.i(TAG, "Scheduling state:${currentWakeState().short}->WAKE ($reason) in ${cooldownMs}ms")
            val r = Runnable {
                postTtsCooldownRunnable = null
                if (!enabled) return@Runnable
                paused = false
                val svc = instance
                if (svc != null) {
                    svc.headlessActive = false
                    svc.wakeTriggeredForSession = false
                }
                transitionState(WakeState.WAKE_LISTENING, reason)
                if (svc != null) {
                    svc.resumeVoskIfReady()
                } else if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    start(appCtx, preferredLang)
                }
            }
            postTtsCooldownRunnable = r
            if (cooldownMs <= 0L) {
                r.run()
            } else {
                mainHandler.postDelayed(r, cooldownMs)
            }
        }

        fun resumeAfterTts(context: Context, cooldownMs: Long = POST_TTS_COOLDOWN_MS) {
            forceResumeToWake(context, "tts_done", cooldownMs)
        }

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

        /** Returns true when trailing words look like an executable command rather than noise/garbled Malayalam. */
        fun isClearOneShotCommand(trailing: String): Pair<Boolean, String> {
            val cleaned = trailing.replace(Regex("^[\\s,.!?;:…—–।-]+|[\\s,.!?;:…—–।-]+$"), "").trim()
            if (cleaned.isEmpty()) return false to "empty"
            if (UNK_TOKEN_RE.containsMatchIn(cleaned)) return false to "unk_garbled"
            val words = cleaned.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val letters = CLEAR_CHAR_RE.findAll(cleaned).count()
            if (letters < 4) return false to "too_short"
            if (words.size == 1 && FILLER_ONLY_RE.matches(words[0])) return false to "filler"
            return true to "ok"
        }

        /**
         * Checks whether a Vosk transcript is a whole-utterance wake word or a one-shot
         * "<wake> <command>" utterance. Mirrors extractOneShotWake() in frontend/src/lib/wakeWord.ts.
         */
        fun extractOneShotWake(raw: String): OneShotOutcome? {
            val normalized = normalizeWakeText(raw)
            val aliasKey = normalizeAliasKey(normalized)
            if (aliasKey.isEmpty() || aliasKey == "unk") return null

            // 1. Exact whole-utterance wake match (includes bare friday, vision, jarvis, and all Ultron aliases).
            val exact = ALIAS_MAP[aliasKey]
            if (exact != null) return OneShotOutcome.WakeOnly(exact)

            // 2. Leading one-shot prefix (never bare "friday", "vision", or "jarvis").
            val trimmed = normalized.replace(Regex("^[\\s,.!?;:…—–।-]+"), "")
            for ((prefix, re) in ONESHOT_PREFIX_REGEXES) {
                val match = re.find(trimmed) ?: continue
                val trailing = match.groupValues[1]
                    .replace(Regex("^[\\s,.!?;:…—–।-]+"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (trailing.isEmpty()) return OneShotOutcome.WakeOnly(prefix)
                val (clear, reason) = isClearOneShotCommand(trailing)
                return if (clear) {
                    OneShotOutcome.OneShot(prefix, trailing)
                } else {
                    OneShotOutcome.Fallback(prefix, trailing, reason)
                }
            }

            // 3. Malayalam primary stem fallback.
            val mlMatch = WAKE_TOKEN_RE.find(normalized)
            if (mlMatch != null) {
                val token = mlMatch.value.trim().trimEnd(',', '.', '!', '?', ';', ':', '…', '—', '–', '।', '-')
                val rest = (normalized.substring(0, mlMatch.range.first) + normalized.substring(mlMatch.range.last + 1))
                    .replace(Regex("^[\\s,.!?;:…—–।-]+"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (!MEANINGFUL_TEXT_RE.containsMatchIn(rest)) return OneShotOutcome.WakeOnly(token)
                val (clear, reason) = isClearOneShotCommand(rest)
                return if (clear) {
                    OneShotOutcome.OneShot(token, rest)
                } else {
                    OneShotOutcome.Fallback(token, rest, reason)
                }
            }

            return null
        }

        /** Returns matched alias/token label (e.g. "our group" or "Ultron"), or null if no wake match. */
        fun matchWakeAlias(text: String): String? = when (val o = extractOneShotWake(text)) {
            is OneShotOutcome.WakeOnly -> o.alias
            is OneShotOutcome.OneShot -> o.alias
            is OneShotOutcome.Fallback -> o.alias
            null -> null
        }

        fun isWakeWord(text: String): Boolean = extractOneShotWake(text) != null

        fun stripWakeWord(text: String): String? {
            return when (val o = extractOneShotWake(text)) {
                is OneShotOutcome.OneShot -> o.command
                is OneShotOutcome.WakeOnly -> ""
                is OneShotOutcome.Fallback -> ""
                null -> null
            }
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
            cancelPendingResume()
            enabled = false
            paused = false
            blockedReason = ""
            wakeOneShot = false
            oneShotLog = ""
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_ENABLED, false)
                .apply()
            val svc = instance
            if (svc != null) {
                svc.shutdownAndStop()
                return
            }
            running = false
            transitionState(WakeState.OFF)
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
            cancelPendingResume()
            paused = true
            val svc = instance
            if (svc != null) {
                svc.pauseListeningForExternal()
            } else if (enabled && status != "no_permission") {
                val cur = currentWakeState()
                if (cur != WakeState.COMMAND && cur != WakeState.SPEAKING) {
                    status = "paused"
                    debugState = "Paused"
                }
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

        /** Called by ReminderAlarmReceiver when a voice-first reminder fires. Returns false if service isn't running/ready. */
        fun speakReminderFromReceiver(context: Context, id: Int, task: String, speech: String): Boolean {
            val svc = instance ?: return false
            if (svc.voskDestroyed || !svc.ttsReady) return false
            svc.triggerReminderSpeech(id, task, speech)
            return true
        }

        /** Called by UltronNotificationListener to read WhatsApp/call notifications aloud cleanly. */
        fun speakExternalAnnouncement(context: Context, text: String) {
            val svc = instance
            if (svc != null && !svc.voskDestroyed && svc.ttsReady && !svc.headlessActive) {
                mainHandler.post {
                    svc.speakHeadlessly(text, isReminder = false)
                }
            } else {
                Log.i(TAG, "speakExternalAnnouncement skipped (service not ready or busy)")
            }
        }

        /** Starts WakeWordService as a foreground service from ReminderAlarmReceiver to speak a reminder via TTS. */
        fun startForReminder(context: Context, id: Int, task: String, speech: String): Boolean {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "Cannot start WakeWordService for reminder: RECORD_AUDIO missing")
                return false
            }
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_REMINDER_SPEAK
                putExtra(EXTRA_REMINDER_ID, id)
                putExtra(EXTRA_REMINDER_TASK, task)
                putExtra(EXTRA_REMINDER_SPEECH, speech)
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "startForegroundService for reminder failed: ${e.javaClass.simpleName}: ${e.message}")
                false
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
    private var partialWakeRunnable: Runnable? = null
    private var headlessCooldownRunnable: Runnable? = null
    private var headlessNoCommandRunnable: Runnable? = null
    @Volatile private var headlessSpeechDetected = false

    // Continuous speech tracking (including [unk]) so talking to someone for >2s won't false-wake.
    private var speechBurstStartMs: Long = 0L
    private var lastSpeechActivityMs: Long = 0L
    private var wakeFirstSeenInBurstMs: Long = -1L
    private var lastSeenWakeAlias: String = ""

    // Headless lock-screen / screen-off / background turn components (never launch Activity).
    private var commandRecognizer: SpeechRecognizer? = null
    private var commandUseForcedLang = true
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var ttsSafetyRunnable: Runnable? = null
    @Volatile private var pendingReminderFailure: Triple<Int, String, String>? = null
    @Volatile private var queuedReminderSpeech: Triple<Int, String, String>? = null
    private var reminderInitTimeoutRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        voskDestroyed = false
        val sens = loadSensitivity(this)
        Log.i(TAG, "Runtime ALIASES (${ALIASES.size}): ${ALIASES.joinToString(", ")}")
        Log.i(TAG, "Runtime grammar:ON (${GRAMMAR_PHRASES.size} phrases): ${GRAMMAR_PHRASES.joinToString(", ")}")
        Log.i(TAG, "Runtime ALIAS_MAP has 'friday': ${"friday" in ALIAS_MAP}, 'vision': ${"vision" in ALIAS_MAP}, 'jarvis': ${"jarvis" in ALIAS_MAP}, 'our group': ${hasOurGroupAlias()}, sens=$sens")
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
            ACTION_REMINDER_SPEAK -> {
                val remId = intent.getIntExtra(EXTRA_REMINDER_ID, 1)
                val task = intent.getStringExtra(EXTRA_REMINDER_TASK).orEmpty().ifBlank { "Reminder" }
                val speech = intent.getStringExtra(EXTRA_REMINDER_SPEECH).orEmpty().ifBlank { "Time to $task." }
                if (!startForegroundCompat("Reminder: $task")) {
                    ReminderAlarmReceiver.postFallbackSoundNotification(this, remId, task, speech, "fgs_start_failed")
                    stopSelf()
                    return START_NOT_STICKY
                }
                running = true
                acquireWakeLock()
                if (ttsReady && tts != null) {
                    triggerReminderSpeech(remId, task, speech)
                } else {
                    queuedReminderSpeech = Triple(remId, task, speech)
                    reminderInitTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable {
                        reminderInitTimeoutRunnable = null
                        val q = queuedReminderSpeech ?: return@Runnable
                        queuedReminderSpeech = null
                        ReminderAlarmReceiver.postFallbackSoundNotification(this, q.first, q.second, q.third, "service_tts_init_timeout")
                    }
                    reminderInitTimeoutRunnable = r
                    mainHandler.postDelayed(r, 10_000L)
                    Log.i(TAG, "Queued reminder id=$remId until service TTS is ready")
                }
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

    private fun clearPartialWakeDebounce() {
        partialWakeRunnable?.let { mainHandler.removeCallbacks(it) }
        partialWakeRunnable = null
    }

    private fun clearHeadlessCooldown() {
        headlessCooldownRunnable?.let { mainHandler.removeCallbacks(it) }
        headlessCooldownRunnable = null
    }

    private fun clearVoskRestart() {
        voskRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        voskRestartRunnable = null
    }

    private fun stopVoskListening() {
        clearVoskRestart()
        clearPartialWakeDebounce()
        val svc = voskService
        voskService = null
        if (svc != null) {
            try { svc.stop() } catch (_: Exception) {}
            try { svc.shutdown() } catch (_: Exception) {}
        }
    }

    private fun pauseListeningForExternal() {
        cancelPendingResume()
        clearCommandWatchdog()
        clearHeadlessCooldown()
        paused = true
        stopVoskListening()
        val cur = currentWakeState()
        if (!headlessActive && enabled && status != "no_permission" && cur != WakeState.COMMAND && cur != WakeState.SPEAKING) {
            status = "paused"
            debugState = "Paused"
            updateNotification("Paused")
        }
    }

    private fun resumeVoskIfReady() {
        if (!enabled || paused || headlessActive || voskDestroyed) return
        ensureVoskAndListen()
    }

    private fun scheduleVoskRestart(delayMs: Long = VOSK_RESTART_MS, silent: Boolean = true) {
        clearVoskRestart()
        if (!enabled || paused || headlessActive || voskDestroyed) return
        restartCount += 1
        if (!silent) {
            status = "restarting"
        }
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
            try {
                recognizer.setWords(true)
            } catch (e: Exception) {
                Log.w(TAG, "Vosk setWords(true) failed", e)
            }
            try {
                recognizer.setPartialWords(true)
            } catch (_: Exception) {
                // Optional on older builds; final results still carry word confidence from setWords(true).
            }
            val grammarTag = "grammar:${if (grammarEnabled) "ON" else "OFF"}"
            val svc = SpeechService(recognizer, VOSK_SAMPLE_RATE)
            voskService = svc
            startCalledCount += 1
            onMainThread = Looper.myLooper() == Looper.getMainLooper()
            readyFired = true
            speechFired = false
            blockedReason = ""
            langMode = "vosk ($grammarTag)"
            lastError = ""
            speechBurstStartMs = 0L
            lastSpeechActivityMs = 0L
            wakeFirstSeenInBurstMs = -1L
            lastSeenWakeAlias = ""
            transitionState(WakeState.WAKE_LISTENING)
            Log.i(TAG, "Vosk SpeechService started (#$startCalledCount) $grammarTag aliases=${ALIASES.size} sens=$wakeSensitivity")

            fun scheduleDebouncedWake(rawText: String, outcome: OneShotOutcome, scoreLine: String) {
                clearPartialWakeDebounce()
                val r = Runnable {
                    partialWakeRunnable = null
                    if (wakeTriggeredForSession || paused || headlessActive || voskDestroyed) return@Runnable
                    lastScoreLog = scoreLine
                    handleWakeDetected(rawText, outcome)
                }
                partialWakeRunnable = r
                mainHandler.postDelayed(r, PARTIAL_WAKE_DEBOUNCE_MS)
            }

            fun evaluateVoskUtterance(source: String, hypothesis: String?, rawText: String, nowMs: Long) {
                val cfg = sensitivityConfig(wakeSensitivity)
                val threshold = activeThreshold()
                val thrStr = "%.2f".format(Locale.US, threshold)
                val tokens = rawText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val words = parseVoskWords(hypothesis, if (source == "partial") "partial_result" else "result")
                val strippedForMatch = tokens.filterNot { it == "[unk]" }.joinToString(" ").trim()
                val normalized = normalizeAliasKey(strippedForMatch)
                val calMode = calibrationMode

                // Find wake phrase position inside the FULL token stream (including [unk] tokens).
                val parsedOutcome = extractOneShotWake(strippedForMatch)
                val matchedAlias = when (parsedOutcome) {
                    is OneShotOutcome.WakeOnly -> parsedOutcome.alias
                    is OneShotOutcome.OneShot -> parsedOutcome.alias
                    is OneShotOutcome.Fallback -> parsedOutcome.alias
                    null -> findEmbeddedAlias(tokens)
                }

                // Calibration mode: never trigger wake/beep/command, just record real final word scores.
                if (calMode != "off") {
                    if (source != "final") return
                    if (matchedAlias == null) {
                        if (normalized.isNotEmpty() && calMode == "ultron") {
                            synchronized(calLock) {
                                calLastEvent = "Heard \"$normalized\" (no alias match)"
                            }
                            Log.i(TAG, "wake:word_score=n/a threshold=$thrStr decision=CAL_NO_ALIAS heard=\"$normalized\"")
                        }
                        return
                    }
                    val calConf = computeWakeConfidence(words, matchedAlias)
                    val calScoreStr = if (calConf >= 0.0) "%.2f".format(Locale.US, calConf) else "n/a"
                    if (calConf >= 0.0) {
                        synchronized(calLock) {
                            if (calMode == "ultron") {
                                if (calUltronScores.size < 5) {
                                    calUltronScores.add(calConf)
                                    calUltronWords.add(matchedAlias)
                                }
                                calLastEvent = "#${calUltronScores.size}: \"$matchedAlias\" ($calScoreStr)"
                                Log.i(TAG, "wake:word_score=$calScoreStr threshold=$thrStr decision=CAL_ULTRON alias=\"$matchedAlias\" count=${calUltronScores.size}/5")
                            } else if (calMode == "noise") {
                                calNoiseHits += 1
                                if (calConf > calNoiseMaxScore) {
                                    calNoiseMaxScore = calConf
                                    calNoiseMaxWord = matchedAlias
                                }
                                calLastEvent = "Noise hit: \"$matchedAlias\" ($calScoreStr) · max ${"%.2f".format(Locale.US, calNoiseMaxScore)}"
                                Log.i(TAG, "wake:word_score=$calScoreStr threshold=$thrStr decision=CAL_NOISE alias=\"$matchedAlias\" max=${"%.2f".format(Locale.US, calNoiseMaxScore)}")
                            }
                        }
                    } else {
                        synchronized(calLock) {
                            calLastEvent = "\"$matchedAlias\" (no word score)"
                        }
                        Log.i(TAG, "wake:word_score=n/a threshold=$thrStr decision=CAL_NO_CONF alias=\"$matchedAlias\"")
                    }
                    return
                }

                if (matchedAlias == null) {
                    lastCompare = "heard=\"$normalized\" match:NO"
                    Log.d(TAG, "Vosk $source silent no-match heard=\"$normalized\"")
                    return
                }

                // Compute acoustic confidence score from Vosk word confidences.
                val confScore = computeWakeConfidence(words, matchedAlias)
                val scoreStr = if (confScore >= 0.0) "%.2f".format(Locale.US, confScore) else "n/a"

                // Diagnostics: keep context metrics only when ENABLE_CONTEXT_REJECTS is re-enabled later.
                val outcome = parsedOutcome ?: OneShotOutcome.WakeOnly(matchedAlias)
                if (ENABLE_CONTEXT_REJECTS) {
                    val pos = locatePhraseTokens(tokens, matchedAlias)
                    val beforeTokens = if (pos != null) tokens.subList(0, pos.first) else emptyList()
                    val afterTokens = if (pos != null) tokens.subList(pos.second, tokens.size) else emptyList()
                    val beforeReal = beforeTokens.count { it != "[unk]" && normalizeAliasKey(it) !in LEADING_FILLER_WORDS }
                    val beforeUnk = beforeTokens.count { it == "[unk]" }
                    val beforeTotal = beforeReal + beforeUnk
                    val afterReal = afterTokens.count { it != "[unk]" }
                    val afterUnk = afterTokens.count { it == "[unk]" }
                    val aliasKey = normalizeAliasKey(matchedAlias)
                    if (wakeFirstSeenInBurstMs < 0L || aliasKey != lastSeenWakeAlias) {
                        wakeFirstSeenInBurstMs = if (speechBurstStartMs > 0L) (nowMs - speechBurstStartMs).coerceAtLeast(0L) else 0L
                        lastSeenWakeAlias = aliasKey
                    }
                    val tsBeforeMs = computeTimestampBeforeWakeMs(words, matchedAlias)
                    val contBeforeMs = maxOf(wakeFirstSeenInBurstMs, tsBeforeMs)
                    if (parsedOutcome == null || contBeforeMs > cfg.maxContinuousMs || beforeReal > cfg.maxBeforeReal || beforeTotal > cfg.maxBeforeTotal || afterUnk > cfg.maxAfterUnk || afterReal > cfg.maxAfterReal) {
                        clearPartialWakeDebounce()
                        val line = "wake:word_score=$scoreStr threshold=$thrStr decision=REJECT alias=\"$matchedAlias\" reason=context"
                        lastScoreLog = line
                        lastCompare = "heard=\"$normalized\" match:NO"
                        Log.i(TAG, line)
                        return
                    }
                }

                // Wait for real confidence score if a partial result has none (never trigger blindly on n/a).
                if (confScore < 0.0) {
                    val line = "wake:word_score=n/a threshold=$thrStr decision=WAIT_CONF alias=\"$matchedAlias\""
                    lastScoreLog = line
                    Log.d(TAG, line)
                    return
                }

                if (confScore < threshold) {
                    clearPartialWakeDebounce()
                    val line = "wake:word_score=$scoreStr threshold=$thrStr decision=REJECT alias=\"$matchedAlias\""
                    lastScoreLog = line
                    lastCompare = "heard=\"$normalized\" match:NO"
                    Log.i(TAG, line)
                    return
                }

                val passLine = "wake:word_score=$scoreStr threshold=$thrStr decision=PASS alias=\"$matchedAlias\""
                lastScoreLog = passLine
                lastCompare = "heard=\"$normalized\" match:YES"
                Log.i(TAG, "$passLine src=$source type=${outcome.javaClass.simpleName}")

                if (source == "partial") {
                    when (outcome) {
                        is OneShotOutcome.OneShot -> {
                            clearPartialWakeDebounce()
                            handleWakeDetected(strippedForMatch, outcome)
                        }
                        is OneShotOutcome.WakeOnly,
                        is OneShotOutcome.Fallback -> {
                            // Debounce so trailing words in one breath can arrive before stopping Vosk.
                            scheduleDebouncedWake(strippedForMatch, outcome, passLine)
                        }
                    }
                } else {
                    clearPartialWakeDebounce()
                    handleWakeDetected(strippedForMatch, outcome)
                }
            }

            svc.startListening(object : VoskListener {
                override fun onPartialResult(hypothesis: String?) {
                    if (wakeTriggeredForSession || paused || headlessActive) return
                    val text = extractVoskText(hypothesis, "partial")
                    if (text.isEmpty()) return
                    val now = System.currentTimeMillis()
                    if (lastSpeechActivityMs == 0L || now - lastSpeechActivityMs > SPEECH_GAP_RESET_MS) {
                        speechBurstStartMs = now
                        wakeFirstSeenInBurstMs = -1L
                        lastSeenWakeAlias = ""
                    }
                    lastSpeechActivityMs = now
                    if (text == "[unk]" || text.replace("[unk]", "").trim().isEmpty()) return
                    speechFired = true
                    partialText = text
                    lastHeard = text
                    evaluateVoskUtterance("partial", hypothesis, text, now)
                }

                override fun onResult(hypothesis: String?) {
                    if (wakeTriggeredForSession || paused || headlessActive) return
                    val text = extractVoskText(hypothesis, "text")
                    val now = System.currentTimeMillis()
                    partialText = ""
                    if (text.isNotEmpty()) {
                        if (lastSpeechActivityMs == 0L || now - lastSpeechActivityMs > SPEECH_GAP_RESET_MS) {
                            speechBurstStartMs = now
                        }
                        lastSpeechActivityMs = now
                    }
                    val cleaned = text.replace("[unk]", "").trim()
                    if (text.isNotEmpty() && cleaned.isNotEmpty()) {
                        speechFired = true
                        lastHeard = cleaned
                        evaluateVoskUtterance("final", hypothesis, text, now)
                    }
                    wakeFirstSeenInBurstMs = -1L
                    lastSeenWakeAlias = ""
                }

                override fun onFinalResult(hypothesis: String?) {
                    onResult(hypothesis)
                }

                override fun onError(exception: Exception?) {
                    if (voskDestroyed || !enabled || paused || headlessActive) return
                    val msg = exception?.message ?: exception?.javaClass?.simpleName ?: "unknown"
                    Log.w(TAG, "Vosk onError: $msg", exception)
                    lastError = "Vosk: $msg"
                    stopVoskListening()
                    scheduleVoskRestart(VOSK_RESTART_MS, silent = false)
                }

                override fun onTimeout() {
                    if (voskDestroyed || !enabled || paused || headlessActive) return
                    stopVoskListening()
                    scheduleVoskRestart(250L, silent = true)
                }
            })
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "Failed to start Vosk SpeechService", e)
            lastError = "Vosk start: $msg"
            debugState = "Vosk start err: $msg"
            status = "error"
            scheduleVoskRestart(VOSK_RESTART_MS, silent = false)
        }
    }

    private data class VoskWord(val word: String, val conf: Double, val start: Double, val end: Double)

    private fun parseVoskWords(hypothesis: String?, arrayKey: String): List<VoskWord> {
        if (hypothesis.isNullOrBlank()) return emptyList()
        return try {
            val root = JSONObject(hypothesis)
            val arr = root.optJSONArray(arrayKey)
                ?: root.optJSONArray(if (arrayKey == "partial_result") "result" else "partial_result")
                ?: return emptyList()
            val out = ArrayList<VoskWord>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val w = obj.optString("word", "").trim()
                if (w.isEmpty()) continue
                val conf = if (obj.has("conf")) obj.optDouble("conf", -1.0) else -1.0
                val start = obj.optDouble("start", -1.0)
                val end = obj.optDouble("end", -1.0)
                out.add(VoskWord(w, conf, start, end))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun findEmbeddedAlias(tokens: List<String>): String? {
        val nonUnk = tokens.filter { it != "[unk]" }.map { normalizeAliasKey(it) }.filter { it.isNotEmpty() }
        if (nonUnk.isEmpty()) return null
        val joined = nonUnk.joinToString(" ")
        for (alias in ALIASES.sortedByDescending { it.length }) {
            val key = normalizeAliasKey(alias)
            if (key.isEmpty()) continue
            if (Regex("(?:^|\\s)${Regex.escape(key)}(?:\\s|$)").containsMatchIn(joined)) {
                return alias
            }
        }
        return null
    }

    private fun locatePhraseTokens(tokens: List<String>, phrase: String): Pair<Int, Int>? {
        val target = normalizeAliasKey(phrase).split(" ").filter { it.isNotEmpty() }
        if (target.isEmpty()) return null
        val normTokens = tokens.map { if (it == "[unk]") "[unk]" else normalizeAliasKey(it) }
        for (i in 0..(normTokens.size - target.size)) {
            var ok = true
            for (j in target.indices) {
                if (normTokens[i + j] != target[j]) {
                    ok = false
                    break
                }
            }
            if (ok) return i to (i + target.size)
        }
        // Fallback: match ignoring [unk] gaps inside multi-word alias.
        val realIdx = mutableListOf<Pair<Int, String>>()
        normTokens.forEachIndexed { idx, t -> if (t != "[unk]" && t.isNotEmpty()) realIdx.add(idx to t) }
        for (i in 0..(realIdx.size - target.size)) {
            var ok = true
            for (j in target.indices) {
                if (realIdx[i + j].second != target[j]) {
                    ok = false
                    break
                }
            }
            if (ok) return realIdx[i].first to (realIdx[i + target.size - 1].first + 1)
        }
        return null
    }

    private fun computeWakeConfidence(words: List<VoskWord>, alias: String): Double {
        if (words.isEmpty()) return -1.0
        val tokens = words.map { it.word }
        val pos = locatePhraseTokens(tokens, alias) ?: return -1.0
        val confs = words.subList(pos.first, pos.second).map { it.conf }.filter { it >= 0.0 }
        if (confs.isEmpty()) return -1.0
        val minConf = confs.minOrNull() ?: return -1.0
        val avgConf = confs.average()
        return (minConf * 0.6 + avgConf * 0.4).coerceIn(0.0, 1.0)
    }

    private fun computeTimestampBeforeWakeMs(words: List<VoskWord>, alias: String): Long {
        if (words.isEmpty()) return 0L
        val firstStart = words.firstOrNull { it.start >= 0.0 }?.start ?: return 0L
        val pos = locatePhraseTokens(words.map { it.word }, alias) ?: return 0L
        val wakeStart = words.getOrNull(pos.first)?.start ?: return 0L
        if (wakeStart < 0.0) return 0L
        return ((wakeStart - firstStart) * 1000.0).toLong().coerceAtLeast(0L)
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

    private fun handleWakeDetected(rawText: String, outcome: OneShotOutcome) {
        if (wakeTriggeredForSession) return
        wakeTriggeredForSession = true
        wakeCount += 1

        val matchedAlias = when (outcome) {
            is OneShotOutcome.WakeOnly -> outcome.alias
            is OneShotOutcome.OneShot -> outcome.alias
            is OneShotOutcome.Fallback -> outcome.alias
        }
        val (screenLabel, screenOffOrLocked) = detectScreenState()
        screenAtWake = screenLabel
        lastWakeAlias = matchedAlias
        val wakeTag = "wake:$matchedAlias"
        Log.i(TAG, "$wakeTag count=#$wakeCount (raw=\"$rawText\", outcome=${outcome.javaClass.simpleName}, screen=$screenLabel, appInForeground=$appInForeground)")

        // Release Vosk + AudioRecord immediately before Google recognizer or TTS runs.
        stopVoskListening()
        partialText = ""

        // Immediate tactile + audible confirmation (short beep ok for both one-shot and wake-only).
        vibrateAndBeep(this)

        when (outcome) {
            is OneShotOutcome.OneShot -> {
                val logLine = "wake:oneshot cmd=\"${outcome.command}\""
                oneShotLog = logLine
                wakeOneShot = true
                wakeText = outcome.command
                Log.i(TAG, "$logLine (path=direct)")
            }
            is OneShotOutcome.Fallback -> {
                val logLine = "wake:oneshot_fallback reason=${outcome.reason} trailing=\"${outcome.trailing}\""
                oneShotLog = logLine
                wakeOneShot = false
                wakeText = ""
                Log.i(TAG, "$logLine (path=beep_stt)")
            }
            is OneShotOutcome.WakeOnly -> {
                oneShotLog = ""
                wakeOneShot = false
                wakeText = ""
                Log.i(TAG, "$wakeTag (path=beep_stt)")
            }
        }

        if (!screenOffOrLocked && appInForeground) {
            // App is open and unlocked: let the HUD handle command/one-shot + reply + cooldown resume.
            paused = true
            if (outcome is OneShotOutcome.OneShot) {
                transitionState(WakeState.COMMAND)
                debugState = "Thinking..."
            } else {
                transitionState(WakeState.COMMAND)
            }
            wakeSeq += 1L
            return
        }

        // Screen off, locked, or app backgrounded/swiped: DO NOT launch MainActivity.
        headlessActive = true
        commandUseForcedLang = true
        if (outcome is OneShotOutcome.OneShot) {
            transitionState(WakeState.COMMAND)
            answerHeadlessly(outcome.command)
        } else {
            transitionState(WakeState.COMMAND)
            mainHandler.postDelayed({ startHeadlessCommandRecognizer() }, COMMAND_START_DELAY_MS)
        }
    }

    private fun clearHeadlessNoCommandTimeout() {
        headlessNoCommandRunnable?.let { mainHandler.removeCallbacks(it) }
        headlessNoCommandRunnable = null
    }

    private fun stopCommandRecognizer() {
        clearHeadlessNoCommandTimeout()
        headlessSpeechDetected = false
        val r = commandRecognizer
        commandRecognizer = null
        if (r != null) {
            try { r.cancel() } catch (_: Exception) {}
            try { r.destroy() } catch (_: Exception) {}
        }
    }

    private fun startHeadlessCommandRecognizer() {
        if (voskDestroyed || !enabled) {
            finishHeadlessTurn(cooldownMs = 0L)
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
        transitionState(WakeState.COMMAND)
        headlessSpeechDetected = false
        val r = try {
            SpeechRecognizer.createSpeechRecognizer(this).also { commandRecognizer = it }
        } catch (e: Exception) {
            Log.e(TAG, "Headless createSpeechRecognizer failed", e)
            lastError = "Cmd init: ${e.message ?: e.javaClass.simpleName}"
            finishHeadlessTurn(cooldownMs = 300L)
            return
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.i(TAG, "Headless command ready (lang=${lang ?: "default"})")
            }
            override fun onBeginningOfSpeech() {
                if (commandRecognizer !== r) return
                headlessSpeechDetected = true
                clearHeadlessNoCommandTimeout()
            }
            override fun onRmsChanged(rmsdB: Float) {
                rmsDb = rmsdB
                rmsCount += 1
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                if (commandRecognizer !== r) return
                val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (t.isNotEmpty()) {
                    headlessSpeechDetected = true
                    clearHeadlessNoCommandTimeout()
                    partialText = t
                }
            }
            override fun onResults(results: Bundle) {
                if (commandRecognizer !== r) return
                clearHeadlessNoCommandTimeout()
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                stopCommandRecognizer()
                partialText = ""
                if (text.isEmpty()) {
                    Log.i(TAG, "wake:no_command_sleep (empty) -> WAKE")
                    finishHeadlessTurn(cooldownMs = 300L)
                    return
                }
                lastHeard = text
                Log.i(TAG, "Headless command heard: $text")
                answerHeadlessly(text)
            }
            override fun onError(error: Int) {
                if (commandRecognizer !== r) return
                clearHeadlessNoCommandTimeout()
                val isSilentError = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                if (isSilentError) {
                    Log.i(TAG, "wake:no_command_sleep (onError=$error) -> WAKE")
                } else {
                    Log.w(TAG, "Headless command onError=$error (lang=${lang ?: "default"})")
                    lastError = "Cmd error $error"
                }
                stopCommandRecognizer()
                if ((error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) && commandUseForcedLang) {
                    commandUseForcedLang = false
                    mainHandler.postDelayed({ startHeadlessCommandRecognizer() }, 250L)
                    return
                }
                finishHeadlessTurn(cooldownMs = 300L)
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!lang.isNullOrBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2_000L)
        }
        try {
            r.startListening(intent)
            val sleepTask = Runnable {
                headlessNoCommandRunnable = null
                if (commandRecognizer !== r || !headlessActive || headlessSpeechDetected) return@Runnable
                Log.i(TAG, "wake:no_command_sleep (3s) -> WAKE")
                lastScoreLog = "wake:no_command_sleep (3s)"
                stopCommandRecognizer()
                finishHeadlessTurn(cooldownMs = 300L)
            }
            headlessNoCommandRunnable = sleepTask
            mainHandler.postDelayed(sleepTask, WAKE_NO_COMMAND_TIMEOUT_MS)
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

    private fun triggerReminderSpeech(id: Int, task: String, speech: String) {
        mainHandler.post {
            cancelPendingResume()
            clearHeadlessCooldown()
            clearTtsSafetyTimeout()
            stopVoskListening()
            stopCommandRecognizer()
            headlessActive = true
            wakeTriggeredForSession = true
            pendingReminderFailure = Triple(id, task, speech)
            Log.i(TAG, "Speaking reminder id=$id via WakeWordService TTS (screen=${detectScreenState().first})")
            speakHeadlessly(speech, isReminder = true)
        }
    }

    private fun handleReminderTtsFailure(reason: String) {
        val info = pendingReminderFailure ?: return
        pendingReminderFailure = null
        ReminderAlarmReceiver.postFallbackSoundNotification(this, info.first, info.second, info.third, reason)
    }

    private fun recordHeadlessTurn(commandText: String, replyText: String) {
        val turnId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        LockedChatHistory.append(this, id = "u-$turnId", role = "user", text = commandText, tsMs = now)
        LockedChatHistory.append(this, id = "a-$turnId", role = "ultron", text = replyText, tsMs = now + 1L)
    }

    @Volatile private var lastHeadlessUserText: String = ""

    private fun answerHeadlessly(commandText: String) {
        // 1. Shared deterministic offline tools FIRST (memory, reminders, time, date/day, battery).
        val local = LocalCommandRouter.route(
            this,
            commandText,
            source = "service",
            prevUserText = lastHeadlessUserText.ifBlank { null }
        )
        if (local != null) {
            if (local.intent == "tool_briefing") {
                status = "thinking"
                debugState = "Briefing..."
                worker.execute {
                    val brief = DailyBriefing.generate(this)
                    recordHeadlessTurn(commandText, ManglishDisplay.toDisplayManglish(brief))
                    speakHeadlessly(ManglishDisplay.normalizeSpeechNumbersMl(brief))
                }
                return
            }
            val localDisplay = ManglishDisplay.toDisplayManglish(local.reply)
            val localSpeech = local.speechReply.ifBlank { local.reply }
            recordHeadlessTurn(commandText, localDisplay)
            speakHeadlessly(localSpeech)
            return
        }
        lastHeadlessUserText = commandText

        status = "thinking"
        debugState = "Thinking..."
        updateNotification("Thinking...")
        worker.execute {
            // 1b. Media playback commands ("YouTube thurannu X trailer open aakki", "Spotifyil X song play chey", "yes"/"open aakki").
            val mediaPlan = MediaPlayerHelper.planMedia(this, commandText)
            if (mediaPlan != null) {
                Log.i(TAG, mediaPlan.log)
                ReminderDebugLog.append(this, mediaPlan.log)
                if (mediaPlan.notInstalled) {
                    val mediaDisplay = ManglishDisplay.toDisplayManglish(mediaPlan.confirmText)
                    ConversationContext.recordTurn(this, commandText, mediaDisplay)
                    recordHeadlessTurn(commandText, mediaDisplay)
                    speakHeadlessly(mediaPlan.confirmText)
                    return@execute
                }
                val result = MediaPlayerHelper.launchWithResult(
                    this,
                    mediaPlan.app,
                    mediaPlan.query,
                    mediaPlan.videoId,
                    mediaPlan.url
                )
                val resDisplay = ManglishDisplay.toDisplayManglish(result.spokenText)
                ConversationContext.recordTurn(this, commandText, resDisplay)
                recordHeadlessTurn(commandText, resDisplay)
                speakHeadlessly(result.spokenText)
                return@execute
            }

            val routes = pickHeadlessRoute(readVaultJson())
            if (routes.isEmpty()) {
                val msg = "Please add a Gemini API key in the app first."
                recordHeadlessTurn(commandText, msg)
                speakHeadlessly(msg)
                return@execute
            }
            val memoryBlock = LongTermMemory.formatForSystemPrompt(this)
            val topic = ConversationContext.updateTopicForUserText(this, commandText)
            val topicNote = ConversationContext.buildTopicPromptNote(topic, commandText)
            val shortCmd = ConversationContext.isShortCommand(commandText)
            val wantsDetailed = ConversationContext.isDetailedRequest(commandText)
            val isLatestQuery = ConversationContext.isLatestNewsOrTrailerQuery(commandText)
            val isWeatherQuery = ConversationContext.isWeatherQuery(commandText)
            val isNewsQuery = ConversationContext.isNewsQuery(commandText)
            val isLongUpdate = ConversationContext.isLongUpdateQuery(commandText) ||
                (ConversationContext.isFollowUp(commandText) && ConversationContext.getLastResults(this).isNotBlank())
            val fetchedWeb = if (isLatestQuery || isNewsQuery) {
                MediaPlayerHelper.fetchLatestWebContextResult(commandText)
            } else {
                null
            }
            if (fetchedWeb != null && !fetchedWeb.ok && isNewsQuery) {
                val failDisplay = "News kittiyilla, veendum nokkatte?"
                val failSpeech = "ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?"
                Log.w(TAG, "Headless news fetch failed for \"$commandText\"; returning fallback without calling Gemini")
                ConversationContext.recordTurn(this, commandText, failDisplay)
                recordHeadlessTurn(commandText, failDisplay)
                speakHeadlessly(failSpeech)
                return@execute
            }
            val webContext = if (fetchedWeb != null) {
                if (fetchedWeb.ok) {
                    ConversationContext.setLastResults(this, fetchedWeb.text)
                }
                " " + fetchedWeb.text
            } else if (ConversationContext.isFollowUp(commandText)) {
                val saved = ConversationContext.getLastResults(this)
                if (saved.isNotBlank()) " Previously fetched results for the same topic \"$topic\": $saved" else ""
            } else {
                ""
            }
            val sysPrompt = ConversationContext.buildSystemPrompt(
                memoryBlock = memoryBlock,
                topicNote = topicNote,
                shortCmd = shortCmd,
                wantsDetailed = wantsDetailed,
                isLatestQuery = isLatestQuery,
                isLongUpdate = isLongUpdate,
                isWeatherQuery = isWeatherQuery,
                isNewsQuery = isNewsQuery,
            ) + webContext
            val prior = ConversationContext.readHistory(this)
            val messages = JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                // Send up to last 9 prior messages + current user turn = 10 messages total every time.
                val startIdx = (prior.length() - (ConversationContext.HISTORY_LIMIT - 1)).coerceAtLeast(0)
                for (i in startIdx until prior.length()) {
                    put(prior.getJSONObject(i))
                }
                put(JSONObject().put("role", "user").put("content", commandText))
            }
            Log.i(TAG, "Headless LLM request msgs=${messages.length() - 1} topic=\"$topic\" detailed=$wantsDetailed long=$isLongUpdate weather=$isWeatherQuery news=$isNewsQuery latest=$isLatestQuery short=$shortCmd webOk=${fetchedWeb?.ok}")
            val evasiveRe = Regex("(?:check|visit|open|go to)\\s+(?:the\\s+)?(?:manorama|indian\\s+express|mathrubhumi|onmanorama|website|google)", RegexOption.IGNORE_CASE)
            for (route in routes) {
                var conn: HttpURLConnection? = null
                try {
                    val body = JSONObject().apply {
                        put("model", route.model)
                        put("messages", messages)
                        if (route.provider == "google") {
                            put("reasoning_effort", "low")
                            put("max_tokens", if (isLongUpdate) 2048 else if (shortCmd) 300 else if (wantsDetailed) 1400 else 600)
                        } else {
                            put("reasoning_effort", "none")
                            put("max_tokens", if (isLongUpdate) 1600 else if (shortCmd) 300 else if (wantsDetailed) 900 else 450)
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
                        val dual = ManglishDisplay.parseDualReply(reply)
                        val displayReply: String
                        val speechReply: String
                        if (fetchedWeb != null && fetchedWeb.ok && evasiveRe.containsMatchIn(dual.display)) {
                            val rawFallback = "Innathe update ithaanu: " + fetchedWeb.snippets.take(4).joinToString(". ")
                            displayReply = ManglishDisplay.toDisplayManglish(rawFallback)
                            speechReply = ManglishDisplay.toSpeechMalayalam(rawFallback)
                        } else {
                            displayReply = dual.display
                            speechReply = dual.speech
                        }
                        Log.i(TAG, "Headless reply from ${route.provider}/${route.model} (json=${dual.isJson}, dispLen=${displayReply.length}, speechMl=${ManglishDisplay.hasMalayalamScript(speechReply)})")
                        ConversationContext.recordTurn(this, commandText, displayReply)
                        // LockedChatHistory stores strictly Latin Manglish; TTS receives ONLY the Malayalam speech field.
                        recordHeadlessTurn(commandText, displayReply)
                        speakHeadlessly(speechReply)
                        return@execute
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Headless ${route.provider}/${route.model} failed: ${e.javaClass.simpleName}")
                } finally {
                    conn?.disconnect()
                }
            }
            val failDisplay = if (isNewsQuery) "News kittiyilla, veendum nokkatte?" else "Sorry, I could not reach the brain right now."
            val failSpeech = if (isNewsQuery) "ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?" else failDisplay
            recordHeadlessTurn(commandText, failDisplay)
            speakHeadlessly(failSpeech)
        }
    }

    private fun initServiceTts() {
        try {
            tts = TextToSpeech(this) { initStatus ->
                ttsReady = initStatus == TextToSpeech.SUCCESS
                val t = tts
                if (!ttsReady || t == null) {
                    Log.e(TAG, "Service TTS init failed status=$initStatus")
                    mainHandler.post {
                        reminderInitTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                        reminderInitTimeoutRunnable = null
                        val q = queuedReminderSpeech
                        queuedReminderSpeech = null
                        if (q != null) {
                            ReminderAlarmReceiver.postFallbackSoundNotification(this, q.first, q.second, q.third, "service_tts_init_$initStatus")
                        }
                    }
                    return@TextToSpeech
                }
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {
                        Log.i(TAG, "Service TTS onStart id=$id")
                        val rem = pendingReminderFailure
                        if (rem != null) {
                            ReminderDebugLog.append(this@WakeWordService, "reminder:tts_start id=${rem.first} mode=service")
                        }
                    }
                    override fun onDone(id: String?) {
                        Log.i(TAG, "Service TTS onDone id=$id")
                        mainHandler.post {
                            pendingReminderFailure = null
                            finishHeadlessTurn()
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        Log.e(TAG, "Service TTS onError id=$id")
                        mainHandler.post {
                            handleReminderTtsFailure("service_tts_onError")
                            finishHeadlessTurn()
                        }
                    }
                    override fun onError(id: String?, errorCode: Int) {
                        Log.e(TAG, "Service TTS onError id=$id code=$errorCode")
                        mainHandler.post {
                            handleReminderTtsFailure("service_tts_onError_$errorCode")
                            finishHeadlessTurn()
                        }
                    }
                })
                Log.i(TAG, "Service TTS ready engine=${t.defaultEngine}")
                mainHandler.post {
                    reminderInitTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    reminderInitTimeoutRunnable = null
                    val q = queuedReminderSpeech
                    queuedReminderSpeech = null
                    if (q != null) {
                        triggerReminderSpeech(q.first, q.second, q.third)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize service TTS", e)
            val q = queuedReminderSpeech
            queuedReminderSpeech = null
            if (q != null) {
                ReminderAlarmReceiver.postFallbackSoundNotification(this, q.first, q.second, q.third, "service_tts_exception")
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

    private fun speakHeadlessly(text: String, isReminder: Boolean = false) {
        mainHandler.post {
            stopCommandRecognizer()
            if (!isReminder) pendingReminderFailure = null
            val t = tts
            if (!ttsReady || t == null) {
                Log.e(TAG, "Headless TTS not ready")
                handleReminderTtsFailure("service_tts_not_ready")
                finishHeadlessTurn(cooldownMs = 300L)
                return@post
            }
            val isMl = MALAYALAM_SCRIPT.containsMatchIn(text) || MANGLISH_WORDS.containsMatchIn(text) || ManglishDisplay.isMalayalamOrManglish(text)
            val ttsText = if (isMl) ManglishDisplay.toSpeechMalayalam(text) else text
            if (isMl) {
                val r = t.setLanguage(MALAYALAM_LOCALE)
                Log.i(TAG, "Headless setLanguage(ml-IN)=$r mlScript=${ManglishDisplay.hasMalayalamScript(ttsText)}")
                if (r < TextToSpeech.LANG_AVAILABLE || t.voice?.locale?.language?.equals("ml", ignoreCase = true) != true) {
                    findMalayalamVoice(t)?.let { v ->
                        val vr = t.setVoice(v)
                        Log.i(TAG, "Headless setVoice(${v.name})=$vr")
                    }
                }
            } else {
                t.setLanguage(Locale.US)
            }
            partialText = ""
            transitionState(WakeState.SPEAKING)
            clearTtsSafetyTimeout()
            val safety = Runnable {
                Log.w(TAG, "Headless TTS safety timeout; resuming Vosk after cooldown")
                handleReminderTtsFailure("service_tts_timeout")
                finishHeadlessTurn(cooldownMs = POST_TTS_COOLDOWN_MS)
            }
            ttsSafetyRunnable = safety
            mainHandler.postDelayed(safety, TTS_SAFETY_TIMEOUT_MS)

            val id = UUID.randomUUID().toString()
            val res = t.speak(ttsText, TextToSpeech.QUEUE_FLUSH, null, id)
            if (res == TextToSpeech.ERROR) {
                Log.e(TAG, "Headless TTS speak() returned ERROR")
                handleReminderTtsFailure("service_tts_speak_error")
                finishHeadlessTurn(cooldownMs = POST_TTS_COOLDOWN_MS)
            }
        }
    }

    private fun clearTtsSafetyTimeout() {
        ttsSafetyRunnable?.let { mainHandler.removeCallbacks(it) }
        ttsSafetyRunnable = null
    }

    private fun finishHeadlessTurn(cooldownMs: Long = POST_TTS_COOLDOWN_MS) {
        clearTtsSafetyTimeout()
        clearHeadlessCooldown()
        stopCommandRecognizer()
        if (!enabled || paused || voskDestroyed) {
            headlessActive = false
            wakeTriggeredForSession = false
            return
        }
        Log.i(TAG, "Headless turn complete; waiting ${cooldownMs}ms cooldown before WAKE_LISTENING")
        val r = Runnable {
            headlessCooldownRunnable = null
            headlessActive = false
            wakeTriggeredForSession = false
            if (enabled && !paused && !voskDestroyed) {
                transitionState(WakeState.WAKE_LISTENING)
                ensureVoskAndListen()
            }
        }
        headlessCooldownRunnable = r
        if (cooldownMs <= 0L) {
            r.run()
        } else {
            mainHandler.postDelayed(r, cooldownMs)
        }
    }

    private fun shutdownAndStop() {
        cancelPendingResume()
        clearCommandWatchdog()
        clearHeadlessCooldown()
        clearHeadlessNoCommandTimeout()
        clearPartialWakeDebounce()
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
        transitionState(WakeState.OFF)
        partialText = ""
        lastWakeAlias = ""
        lastCompare = ""
        wakeOneShot = false
        oneShotLog = ""
        grammarEnabled = false
        rmsDb = 0f
        rmsCount = 0
        readyFired = false
        speechFired = false
        stopSelf()
    }

    override fun onDestroy() {
        voskDestroyed = true
        cancelPendingResume()
        clearCommandWatchdog()
        clearHeadlessCooldown()
        clearHeadlessNoCommandTimeout()
        clearPartialWakeDebounce()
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

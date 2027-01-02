package com.ultron.phone

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import app.tauri.PermissionState
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.Permission
import app.tauri.annotation.PermissionCallback
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@InvokeArg
class ListenArgs {
    var lang: String = "ml-IN"
    var fromWake: Boolean = false
}

@InvokeArg
class WakeArgs {
    var lang: String = "ml-IN"
    var requestPermissions: Boolean = false
    var sensitivity: String = ""
}

@InvokeArg
class WakeSensitivityArgs {
    var sensitivity: String = "medium"
}

@InvokeArg
class WakeCalibrationArgs {
    var action: String = "off" // ultron | noise | off | apply | reset
}

@InvokeArg
class SpeakArgs {
    var text: String = ""
    var lang: String = "en-US"
}

@InvokeArg
class QrArgs {
    var gray: String = "" // base64, one brightness byte per pixel
    var width: Int = 0
}

@InvokeArg
class RouteLocalArgs {
    var text: String = ""
    var prevUserText: String = ""
    var source: String = "typed"
}

@InvokeArg
class ResumeWakeArgs {
    var reason: String = "tts_done"
}

@InvokeArg
class StopArgs {
    var resumeWake: Boolean = true
    var reason: String = "manual_stop"
}

@InvokeArg
class ConvTurnArgs {
    var user: String = ""
    var assistant: String = ""
}

@InvokeArg
class MediaTextArgs {
    var text: String = ""
}

@InvokeArg
class LaunchMediaArgs {
    var app: String = "youtube"
    var query: String = ""
    var videoId: String = ""
    var url: String = ""
}

@InvokeArg
class OpenUrlArgs {
    var url: String = ""
}

@InvokeArg
class ExportBackupArgs {
    var localStorageJson: String = "{}"
}

@InvokeArg
class ImportBackupArgs {
    var json: String = ""
}

@InvokeArg
class BriefingConfigArgs {
    var city: String = "Kochi"
    var earningsTarget: Int = 1500
    var includeWeather: Boolean = true
    var includeReminders: Boolean = true
    var includeEarnings: Boolean = true
    var includeNews: Boolean = true
}

@InvokeArg
class ExpenseListArgs {
    var month: String = ""
}

@InvokeArg
class ExpenseAddArgs {
    var amount: Double = 0.0
    var category: String = ""
    var note: String = ""
    var date: String = ""
    var type: String = ""
}

@InvokeArg
class ExpenseUpdateArgs {
    var id: String = ""
    var amount: Double = 0.0
    var category: String = ""
    var note: String = ""
    var date: String = ""
    var qty: Double = -1.0
    var ts: Long = -1L
    var type: String = ""
}

@InvokeArg
class ExpenseDeleteArgs {
    var id: String = ""
}

@InvokeArg
class ExpenseRatesArgs {
    var ratesJson: String = "[]"
}

@InvokeArg
class AccountBalanceSetArgs {
    var amount: Double = 0.0
    var mode: String = "set"
}

@InvokeArg
class DebtAddArgs {
    var person: String = ""
    var direction: String = "kodukkanund"
    var amount: Double = 0.0
    var note: String = ""
}

@InvokeArg
class DebtUpdateArgs {
    var id: String = ""
    var person: String = ""
    var direction: String = ""
    var amount: Double = -1.0
    var remaining: Double = -1.0
    var note: String = ""
    var settled: String = ""
}

@InvokeArg
class DebtIdArgs {
    var id: String = ""
}

@InvokeArg
class AlarmIdArgs {
    var id: Int = -1
}

@InvokeArg
class NotifReaderConfigArgs {
    var enabled: Boolean = false
    var readWhatsApp: Boolean = true
    var readCalls: Boolean = true
    var readSms: Boolean = false
    var muteDuringCall: Boolean = true
    var perAppJson: String = ""
}

@InvokeArg
class UpdateConfigArgs {
    var workerUrl: String = ""
    var password: String = ""
}

@InvokeArg
class UpdateDownloadArgs {
    var assetId: String = ""
    var apkName: String = ""
    var expectedSize: Long = 0L
    var localStorageJson: String = "{}"
}

/**
 * The phone's own ears and voice for the Ultron HUD (Android's WebView has no
 * Web Speech API). listen: one sentence via SpeechRecognizer. speak: Android
 * TextToSpeech, resolved when the sentence finishes. stop: cut both off.
 * qr: the text of a QR code in one camera picture (Android's web BarcodeDetector
 * needs a Google module many phones lack, and then silently finds nothing).
 * Nothing here talks to the network itself; Android's recognizer may.
 */
@TauriPlugin(
    permissions = [
        Permission(strings = [Manifest.permission.RECORD_AUDIO], alias = "microphone"),
        Permission(strings = [Manifest.permission.POST_NOTIFICATIONS], alias = "notifications")
    ]
)
class VoicePlugin(private val activity: Activity) : Plugin(activity) {
    companion object {
        private const val TAG = "VoicePlugin"
        private const val MAX_DISCONNECTS = 3
        private const val WAKE_RESTART_MS = 200L
        private const val WAKE_ERROR_BACKOFF_MS = 1_000L
        private const val COMMAND_RESTART_MS = 200L
        private const val MIC_HANDOFF_DELAY_MS = 300L
        private const val HANDOFF_RESUME_MS = 300L
        private const val TTS_DONE_COOLDOWN_MS = 800L
        private const val WAKE_BUSY_RESTART_MS = 300L
        private const val SILENCE_COMPLETE_MS = 3_000L
        private const val SILENCE_MINIMUM_MS = 5_000L
        private const val COMMAND_SILENCE_COMPLETE_MS = 1_500L
        private const val COMMAND_SILENCE_MINIMUM_MS = 2_000L
        private const val POST_SPEECH_FINAL_GRACE_MS = 1_500L
        private const val WAKE_NO_COMMAND_TIMEOUT_MS = 3_000L
        private const val WAKE_LANG = "en-IN"
        private const val COMMAND_LANG = "ml-IN"
        private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
        private val MANGLISH_WORDS = Regex(
            "\\b(aanu|ennu|cheyyu|njan|entha|engane|illa|undu|venam|parayu|ormichu|vechu|vechittundu|marannu|kalayu|orkkuka|kittiyilla|veendum|nokkatte|vartha|varthakal|innathe|puthiya|aayi|mazha|kochi|ernakulam|naale|innu|aano|alle|und|poyi|vannu|koode|kurichu|paranj|parayam|cheythu|sheri|mathi|ezhunettu|kalavastha)\\b",
            RegexOption.IGNORE_CASE
        )
        private val MALAYALAM_LOCALE = Locale("ml", "IN")
    }

    private enum class VoiceState { IDLE, LISTENING, THINKING, SPEAKING }
    private enum class RecognizerMode { NONE, WAKE, COMMAND }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager by lazy {
        activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    // Single shared SpeechRecognizer instance (always created/started/destroyed on main thread with Activity context).
    private var recognizer: SpeechRecognizer? = null
    private var recognizerMode = RecognizerMode.NONE
    private var retryRunnable: Runnable? = null
    private var postSpeechTimeoutRunnable: Runnable? = null
    private var wakeNoCommandRunnable: Runnable? = null
    private var currentListenFromWake = false
    private var commandSpeechDetected = false
    private var lastCommandPartial = ""
    private var pending: Invoke? = null // the listen call still waiting for a sentence
    private var disconnects = 0 // error 11s in a row, without a sentence in between
    private var wakeUseForcedLang = true
    private var wakePreferOffline = true
    private var wakeMutedStream = false
    private var wakeDisconnects = 0
    private var wakeTriggeredForSession = false
    private var tts: TextToSpeech? = null
    @Volatile private var state = VoiceState.IDLE
    @Volatile private var ttsReady = false
    @Volatile private var englishLocale: Locale = Locale.US
    private val speaking = ConcurrentHashMap<String, Invoke>()

    private fun muteMusicForWake() {
        if (wakeMutedStream) return
        if (state == VoiceState.SPEAKING || speaking.isNotEmpty()) return
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            wakeMutedStream = true
            Log.i(TAG, "Muted STREAM_MUSIC for wake startListening")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to mute STREAM_MUSIC", e)
        }
    }

    private fun unmuteMusicFromWake() {
        if (!wakeMutedStream) return
        wakeMutedStream = false
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            Log.i(TAG, "Unmuted STREAM_MUSIC after wake callback")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unmute STREAM_MUSIC", e)
        }
    }

    private fun setState(next: VoiceState) {
        val prev = state
        if (prev != next) {
            state = next
            Log.i(TAG, "state $prev -> $next")
        }
    }

    private fun isMalayalamText(text: String): Boolean =
        MALAYALAM_SCRIPT.containsMatchIn(text) || MANGLISH_WORDS.containsMatchIn(text)

    private fun shortErrorName(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
        SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
        SpeechRecognizer.ERROR_SERVER -> "SERVER"
        SpeechRecognizer.ERROR_CLIENT -> "CLIENT_ERROR"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "SERVER_DISCONNECTED"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "LANGUAGE_NOT_SUPPORTED"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "LANGUAGE_UNAVAILABLE"
        SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "CANNOT_CHECK_SUPPORT"
        else -> "UNKNOWN"
    }

    private fun recognizerErrorName(code: Int): String = "ERROR_${shortErrorName(code)}"

    private fun formatErrorDebug(code: Int): String = "Error $code ${shortErrorName(code)}"

    private fun ttsLangResultName(code: Int): String = when (code) {
        TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> "LANG_COUNTRY_VAR_AVAILABLE"
        TextToSpeech.LANG_COUNTRY_AVAILABLE -> "LANG_COUNTRY_AVAILABLE"
        TextToSpeech.LANG_AVAILABLE -> "LANG_AVAILABLE"
        TextToSpeech.LANG_MISSING_DATA -> "LANG_MISSING_DATA"
        TextToSpeech.LANG_NOT_SUPPORTED -> "LANG_NOT_SUPPORTED"
        else -> "CODE_$code"
    }

    /** Shared SpeechRecognizer Intent setup; command mode uses ~1.5s silence auto-stop, wake mode tries offline with fallback. */
    private fun buildRecognizerIntent(
        language: String?,
        partialResults: Boolean,
        preferOffline: Boolean = false,
        isCommand: Boolean = false
    ): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            val completeMs = if (isCommand) COMMAND_SILENCE_COMPLETE_MS else SILENCE_COMPLETE_MS
            val minimumMs = if (isCommand) COMMAND_SILENCE_MINIMUM_MS else SILENCE_MINIMUM_MS
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!language.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            }
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partialResults)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, completeMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, completeMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, minimumMs)
            if (preferOffline) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

    /** Must run on the main thread. Reuses the single Activity-context SpeechRecognizer instance. */
    private fun getOrCreateRecognizer(): SpeechRecognizer =
        recognizer ?: SpeechRecognizer.createSpeechRecognizer(activity).also { recognizer = it }

    private fun clearPendingRetry() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
    }

    private fun clearPostSpeechTimeout() {
        postSpeechTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        postSpeechTimeoutRunnable = null
    }

    private fun clearWakeNoCommandTimeout() {
        wakeNoCommandRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeNoCommandRunnable = null
    }

    private fun armPostSpeechTimeout(invoke: Invoke, delayMs: Long = POST_SPEECH_FINAL_GRACE_MS) {
        clearPostSpeechTimeout()
        val runnable = Runnable {
            postSpeechTimeoutRunnable = null
            if (pending !== invoke || recognizerMode != RecognizerMode.COMMAND) return@Runnable
            val partial = lastCommandPartial.trim()
            if (partial.isNotEmpty()) {
                Log.i(TAG, "Command post-speech ${delayMs}ms silence reached; delivering partial (len=${partial.length})")
                WakeWordService.lastHeard = partial
                try { recognizer?.cancel() } catch (_: Exception) {}
                answer(invoke, partial, nextState = VoiceState.THINKING)
            } else {
                val timeoutReason = if (currentListenFromWake) "wake_timeout" else "timeout"
                Log.i(TAG, "Command post-speech ${delayMs}ms silence reached with empty partial; finishing -> WAKE ($timeoutReason)")
                finishCommandTimeout(invoke, timeoutReason, scheduleWakeResume = true)
            }
        }
        postSpeechTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    /** Cleanly terminates command listening and transitions back to WAKE without restarting in a loop. */
    private fun finishCommandTimeout(invoke: Invoke?, reason: String, scheduleWakeResume: Boolean = true) {
        clearPendingRetry()
        clearPostSpeechTimeout()
        clearWakeNoCommandTimeout()
        currentListenFromWake = false
        commandSpeechDetected = false
        lastCommandPartial = ""
        recognizerMode = RecognizerMode.NONE
        val r = recognizer
        recognizer = null
        if (r != null) {
            try { r.cancel() } catch (e: Exception) { Log.w(TAG, "recognizer.cancel() failed", e) }
            try { r.destroy() } catch (e: Exception) { Log.w(TAG, "recognizer.destroy() failed", e) }
        }
        val toResolve = if (invoke != null && pending === invoke) {
            pending = null
            invoke
        } else if (invoke == null) {
            val prev = pending
            pending = null
            prev
        } else {
            null
        }
        disconnects = 0
        setState(VoiceState.IDLE)
        if (toResolve != null) {
            val out = JSObject()
            out.put("text", "")
            out.put("done", true)
            out.put("reason", reason)
            toResolve.resolve(out)
        }
        if (scheduleWakeResume && WakeWordService.enabled) {
            WakeWordService.forceResumeToWake(activity, reason, HANDOFF_RESUME_MS)
        }
    }

    /** Must run on the main thread. Cancels and destroys the active recognizer so no two instances overlap. */
    private fun destroyRecognizerInternal(resolvePendingAsEmpty: Boolean = false, doneReason: String = "manual_stop") {
        clearPendingRetry()
        clearPostSpeechTimeout()
        clearWakeNoCommandTimeout()
        currentListenFromWake = false
        commandSpeechDetected = false
        lastCommandPartial = ""
        recognizerMode = RecognizerMode.NONE
        val r = recognizer
        recognizer = null
        if (r != null) {
            try { r.cancel() } catch (e: Exception) { Log.w(TAG, "recognizer.cancel() failed", e) }
            try { r.destroy() } catch (e: Exception) { Log.w(TAG, "recognizer.destroy() failed", e) }
        }
        val prev = pending
        if (prev != null) {
            pending = null
            if (resolvePendingAsEmpty) {
                val out = JSObject()
                out.put("text", "")
                out.put("done", true)
                out.put("reason", doneReason)
                prev.resolve(out)
            }
        }
    }

    /** Must run on the main thread. Stops any active recognizer (wake or command) or queued retry. */
    private fun cancelRecognizerInternal(resolvePendingAsEmpty: Boolean, doneReason: String = "manual_stop") {
        clearPendingRetry()
        clearPostSpeechTimeout()
        clearWakeNoCommandTimeout()
        currentListenFromWake = false
        commandSpeechDetected = false
        lastCommandPartial = ""
        recognizerMode = RecognizerMode.NONE
        try {
            recognizer?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "recognizer.cancel() failed", e)
        }
        val prev = pending
        if (prev != null) {
            pending = null
            if (resolvePendingAsEmpty) {
                val out = JSObject()
                out.put("text", "")
                out.put("done", true)
                out.put("reason", doneReason)
                prev.resolve(out)
            }
        }
    }

    private fun scheduleRetry(invoke: Invoke, lang: String, delayMs: Long = COMMAND_RESTART_MS) {
        clearPendingRetry()
        val safeDelay = delayMs.coerceAtLeast(COMMAND_RESTART_MS)
        Log.i(TAG, "Scheduling command recognizer retry in ${safeDelay}ms (lang=$lang)")
        val runnable = Runnable {
            retryRunnable = null
            if (pending === invoke && recognizerMode == RecognizerMode.COMMAND && state == VoiceState.LISTENING && speaking.isEmpty()) {
                begin(invoke, lang)
            } else {
                Log.i(TAG, "Skipping scheduled retry (pendingMatch=${pending === invoke}, mode=$recognizerMode, state=$state, speaking=${speaking.size})")
            }
        }
        retryRunnable = runnable
        mainHandler.postDelayed(runnable, safeDelay)
    }

    override fun load(webView: WebView) {
        WakeWordService.appInForeground = true
        try {
            ExpenseStore.migrateItemVariants(activity)
        } catch (e: Exception) {
            Log.w(TAG, "Expense variant migration failed", e)
        }
        WakeWordService.onCommandWatchdog = {
            activity.runOnUiThread {
                Log.w(TAG, "VoicePlugin handling COMMAND watchdog -> IDLE (WakeWordService resumes WAKE)")
                finishCommandTimeout(pending, "watchdog", scheduleWakeResume = false)
            }
        }
        activity.runOnUiThread {
            try {
                ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        WakeWordService.appInForeground = true
                    }
                    override fun onStop(owner: LifecycleOwner) {
                        WakeWordService.appInForeground = false
                    }
                })
            } catch (e: Exception) {
                Log.w(TAG, "Unable to attach ProcessLifecycleOwner observer", e)
            }
        }
        tts = TextToSpeech(activity) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            val t = tts
            if (!ttsReady || t == null) {
                Log.e(TAG, "TextToSpeech init failed with status=$status")
            } else {
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String) {
                        Log.i(TAG, "TTS onStart id=$id")
                    }
                    override fun onDone(id: String) {
                        Log.i(TAG, "TTS onDone id=$id")
                        speaking.remove(id)?.resolve()
                        if (speaking.isEmpty() && state == VoiceState.SPEAKING) setState(VoiceState.IDLE)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String) {
                        Log.e(TAG, "TTS onError id=$id")
                        speaking.remove(id)?.resolve()
                        if (speaking.isEmpty() && state == VoiceState.SPEAKING) setState(VoiceState.IDLE)
                    }
                    override fun onError(id: String?, errorCode: Int) {
                        Log.e(TAG, "TTS onError id=$id errorCode=$errorCode")
                        if (id != null) speaking.remove(id)?.resolve()
                        if (speaking.isEmpty() && state == VoiceState.SPEAKING) setState(VoiceState.IDLE)
                    }
                    override fun onStop(id: String, interrupted: Boolean) {
                        Log.i(TAG, "TTS onStop id=$id interrupted=$interrupted")
                        speaking.remove(id)?.resolve()
                        if (speaking.isEmpty() && state == VoiceState.SPEAKING) setState(VoiceState.IDLE)
                    }
                })
                val mlAvailability = t.isLanguageAvailable(MALAYALAM_LOCALE)
                val mlVoice = findMalayalamVoice(t)
                Log.i(
                    TAG,
                    "TTS ready engine=${t.defaultEngine} mlAvailability=${ttsLangResultName(mlAvailability)} ($mlAvailability) mlVoice=${mlVoice?.name}"
                )
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasNotificationsPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun buildWakeStatusJson(): JSObject = JSObject().apply {
        put("enabled", WakeWordService.enabled)
        put("running", WakeWordService.running)
        put("paused", WakeWordService.paused)
        put("status", WakeWordService.status)
        put("debugState", WakeWordService.debugState)
        put("rmsDb", WakeWordService.rmsDb.toDouble())
        put("rmsCount", WakeWordService.rmsCount)
        put("entryCount", WakeWordService.entryCount)
        put("startCalledCount", WakeWordService.startCalledCount)
        put("onMainThread", WakeWordService.onMainThread)
        put("readyFired", WakeWordService.readyFired)
        put("speechFired", WakeWordService.speechFired)
        put("blockedReason", WakeWordService.blockedReason)
        put("partialText", WakeWordService.partialText)
        put("restartCount", WakeWordService.restartCount)
        put("lastHeard", WakeWordService.lastHeard)
        put("lastError", WakeWordService.lastError)
        put("langMode", WakeWordService.langMode)
        put("screenAtWake", WakeWordService.screenAtWake)
        put("lastWakeAlias", WakeWordService.lastWakeAlias)
        put("lastCompare", WakeWordService.lastCompare)
        put("wakeCount", WakeWordService.wakeCount)
        put("aliasCount", WakeWordService.ALIASES.size)
        put("ourGroupLoaded", WakeWordService.hasOurGroupAlias())
        put("grammarEnabled", WakeWordService.grammarEnabled)
        put("aliasList", WakeWordService.ALIASES.joinToString(", "))
        put("ignoringBatteryOpt", WakeWordService.isIgnoringBatteryOptimizations(activity))
        put("permissionGranted", hasRecordAudioPermission())
        put("notificationPermissionGranted", hasNotificationsPermission())
        put("wakeSeq", WakeWordService.wakeSeq)
        put("wakeText", WakeWordService.wakeText)
        put("wakeState", WakeWordService.wakeState)
        put("stateTrace", WakeWordService.stateTrace)
        put("wakeOneShot", WakeWordService.wakeOneShot)
        put("oneShotLog", WakeWordService.oneShotLog)
        put("exactAlarmGranted", ReminderDebugLog.canScheduleExactAlarms(activity))
        put("reminderLog", ReminderDebugLog.read(activity))
        put("lockedChatCount", LockedChatHistory.count(activity))
        put("memoryCount", LongTermMemory.count(activity))
        put("wakeSensitivity", WakeWordService.wakeSensitivity)
        put("wakeScoreLog", WakeWordService.lastScoreLog)
        put("activeThreshold", Math.round(WakeWordService.activeThreshold() * 100.0) / 100.0)
        put("calibratedThreshold", if (WakeWordService.calibratedThreshold > 0.0) Math.round(WakeWordService.calibratedThreshold * 100.0) / 100.0 else -1.0)
        put("calibrationMode", WakeWordService.calibrationMode)
        put("calUltronScoresJson", org.json.JSONArray(WakeWordService.calUltronScoresSnapshot().map { Math.round(it * 100.0) / 100.0 }).toString())
        put("calUltronWordsJson", org.json.JSONArray(WakeWordService.calUltronWordsSnapshot()).toString())
        put("calNoiseMaxScore", Math.round(WakeWordService.calNoiseMaxScore * 100.0) / 100.0)
        put("calNoiseMaxWord", WakeWordService.calNoiseMaxWord)
        put("calNoiseHits", WakeWordService.calNoiseHits)
        put("calLastEvent", WakeWordService.calLastEvent)
        put("calStartedAtMs", WakeWordService.calStartedAtMs)
    }

    private fun startWakeInternal() {
        activity.runOnUiThread {
            if (!WakeWordService.enabled) {
                val reason = "enabled=false"
                WakeWordService.blockedReason = reason
                WakeWordService.debugState = "BLOCKED: $reason"
                Log.w(TAG, "startWakeInternal early return: $reason")
                return@runOnUiThread
            }
            if (!hasRecordAudioPermission()) {
                val reason = "RECORD_AUDIO denied"
                WakeWordService.status = "no_permission"
                WakeWordService.blockedReason = reason
                WakeWordService.debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
                WakeWordService.lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
                Log.w(TAG, "startWakeInternal early return: $reason")
                return@runOnUiThread
            }
            if (pending != null || state == VoiceState.SPEAKING || speaking.isNotEmpty()) {
                val reason = "pending=${pending != null}, state=$state, speaking=${speaking.size}"
                WakeWordService.paused = true
                WakeWordService.status = "paused"
                WakeWordService.blockedReason = reason
                WakeWordService.debugState = "BLOCKED: $reason"
                Log.w(TAG, "startWakeInternal early return: $reason")
                return@runOnUiThread
            }
            // Stop any legacy in-plugin wake SpeechRecognizer so Vosk owns the mic exclusively.
            if (recognizerMode == RecognizerMode.WAKE) {
                destroyRecognizerInternal(resolvePendingAsEmpty = false)
            }
            WakeWordService.blockedReason = ""
            WakeWordService.paused = false
            WakeWordService.status = "starting"
            WakeWordService.start(activity, WakeWordService.preferredLang)
        }
    }

    private fun pauseWakeInternal(destroyRecognizer: Boolean = true) {
        WakeWordService.cancelPendingResume()
        WakeWordService.paused = true
        unmuteMusicFromWake()
        WakeWordService.pause(activity)
        if (recognizerMode == RecognizerMode.WAKE) {
            if (destroyRecognizer) {
                destroyRecognizerInternal(resolvePendingAsEmpty = false)
            } else {
                cancelRecognizerInternal(resolvePendingAsEmpty = false)
            }
        }
    }

    private fun scheduleWakeRetry(delayMs: Long = WAKE_RESTART_MS) {
        clearPendingRetry()
        if (!WakeWordService.enabled || WakeWordService.paused || pending != null || state == VoiceState.SPEAKING || speaking.isNotEmpty()) {
            val reason = "retry skip: enabled=${WakeWordService.enabled}, paused=${WakeWordService.paused}, pending=${pending != null}, state=$state, speaking=${speaking.size}"
            WakeWordService.blockedReason = reason
            Log.w(TAG, reason)
            return
        }
        WakeWordService.status = "restarting"
        WakeWordService.restartCount += 1
        val count = WakeWordService.restartCount
        Log.i(TAG, "Scheduling wake restart #$count in ${delayMs}ms (useForcedLang=$wakeUseForcedLang, preferOffline=$wakePreferOffline)")
        val runnable = Runnable {
            retryRunnable = null
            if (WakeWordService.enabled && !WakeWordService.paused && pending == null && state != VoiceState.SPEAKING && speaking.isEmpty()) {
                beginWake()
            } else {
                val reason = "retry abort: enabled=${WakeWordService.enabled}, paused=${WakeWordService.paused}, pending=${pending != null}, state=$state, speaking=${speaking.size}"
                WakeWordService.blockedReason = reason
                Log.w(TAG, reason)
            }
        }
        retryRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    /**
     * Runs foreground wake loop through the Activity-context VoicePlugin recognizer path
     * (reusing the same recognizer with cancel() + startListening() between cycles).
     */
    private fun beginWake() {
        val isMain = Looper.myLooper() == Looper.getMainLooper()
        WakeWordService.onMainThread = isMain
        if (!WakeWordService.enabled || WakeWordService.paused || pending != null || state == VoiceState.SPEAKING || speaking.isNotEmpty()) {
            val reason = "enabled=${WakeWordService.enabled}, paused=${WakeWordService.paused}, pending=${pending != null}, state=$state, speaking=${speaking.size}"
            WakeWordService.blockedReason = reason
            WakeWordService.debugState = "BLOCKED: $reason"
            Log.w(TAG, "beginWake early return: $reason")
            return
        }
        if (!hasRecordAudioPermission()) {
            val reason = "RECORD_AUDIO denied"
            WakeWordService.blockedReason = reason
            WakeWordService.status = "no_permission"
            WakeWordService.debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
            WakeWordService.lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
            return
        }
        WakeWordService.blockedReason = ""
        val activeLang = if (wakeUseForcedLang) WAKE_LANG else null
        val modeTag = if (wakePreferOffline) "offline" else "online"
        WakeWordService.langMode = "${activeLang ?: "default"} ($modeTag)"
        WakeWordService.partialText = ""
        WakeWordService.rmsDb = 0f
        WakeWordService.rmsCount = 0
        WakeWordService.readyFired = false
        WakeWordService.speechFired = false
        wakeTriggeredForSession = false

        // Reuse the existing wake recognizer with cancel() instead of destroy+create every cycle.
        // Only recreate when null or after switching away from COMMAND mode.
        val r = if (recognizer != null && recognizerMode == RecognizerMode.WAKE) {
            try {
                recognizer?.cancel()
            } catch (e: Exception) {
                Log.w(TAG, "wake recognizer.cancel() failed", e)
            }
            recognizer!!
        } else {
            if (recognizer != null) {
                destroyRecognizerInternal(resolvePendingAsEmpty = false)
            }
            try {
                SpeechRecognizer.createSpeechRecognizer(activity).also { recognizer = it }
            } catch (e: Exception) {
                Log.e(TAG, "createSpeechRecognizer failed in wake mode", e)
                WakeWordService.status = "error"
                WakeWordService.debugState = "Create error: ${e.message ?: e.javaClass.simpleName}"
                WakeWordService.lastError = WakeWordService.debugState
                return
            }
        }

        recognizerMode = RecognizerMode.WAKE
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (recognizer !== r || recognizerMode != RecognizerMode.WAKE || WakeWordService.paused) return
                unmuteMusicFromWake()
                WakeWordService.readyFired = true
                WakeWordService.status = "listening"
                WakeWordService.debugState = "Ready"
                Log.i(TAG, "Wake onReadyForSpeech (langMode=${WakeWordService.langMode}, #${WakeWordService.restartCount})")
            }

            override fun onBeginningOfSpeech() {
                if (recognizer !== r || recognizerMode != RecognizerMode.WAKE || WakeWordService.paused) return
                WakeWordService.speechFired = true
                WakeWordService.debugState = "Hearing speech..."
                Log.i(TAG, "Wake onBeginningOfSpeech")
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (recognizer !== r || recognizerMode != RecognizerMode.WAKE || WakeWordService.paused) return
                WakeWordService.rmsDb = rmsdB
                WakeWordService.rmsCount += 1
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (recognizer !== r || recognizerMode != RecognizerMode.WAKE) return
                unmuteMusicFromWake()
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (recognizer !== r || recognizerMode != RecognizerMode.WAKE || WakeWordService.paused || wakeTriggeredForSession) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    ?: ""
                if (text.isEmpty()) return
                WakeWordService.partialText = text
                WakeWordService.lastHeard = text
                WakeWordService.lastError = ""
                Log.i(TAG, "Wake onPartialResults (${WakeWordService.langMode}): $text")
                if (WakeWordService.isWakeWord(text)) {
                    onWakeDetected(text)
                }
            }

            override fun onResults(results: Bundle) {
                if (recognizer !== r || recognizerMode != RecognizerMode.WAKE || WakeWordService.paused || wakeTriggeredForSession) return
                unmuteMusicFromWake()
                val text = results
                    .getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    ?: ""
                WakeWordService.partialText = ""
                if (text.isNotEmpty()) {
                    wakeDisconnects = 0
                    WakeWordService.lastHeard = text
                    WakeWordService.lastError = ""
                    Log.i(TAG, "Wake onResults (${WakeWordService.langMode}): $text")
                    if (WakeWordService.isWakeWord(text)) {
                        onWakeDetected(text)
                        return
                    }
                }
                scheduleWakeRetry(WAKE_RESTART_MS)
            }

            override fun onError(error: Int) {
                if (recognizer !== r || recognizerMode != RecognizerMode.WAKE || WakeWordService.paused || wakeTriggeredForSession) return
                unmuteMusicFromWake()
                val debug = formatErrorDebug(error)
                WakeWordService.debugState = debug
                WakeWordService.lastError = debug
                WakeWordService.partialText = ""
                Log.w(TAG, "Wake onError $debug langMode=${WakeWordService.langMode} ready=${WakeWordService.readyFired}")

                when (error) {
                    // Destroy recognizer only on errors 5 (CLIENT), 8 (RECOGNIZER_BUSY), and 9 (INSUFFICIENT_PERMISSIONS).
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        WakeWordService.status = "no_permission"
                        destroyRecognizerInternal(resolvePendingAsEmpty = false)
                        return
                    }
                    SpeechRecognizer.ERROR_CLIENT -> {
                        WakeWordService.status = "error"
                        destroyRecognizerInternal(resolvePendingAsEmpty = false)
                        return
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        destroyRecognizerInternal(resolvePendingAsEmpty = false)
                        scheduleWakeRetry(WAKE_BUSY_RESTART_MS)
                        return
                    }
                    // Errors 12/13: if offline pack missing, fall back to online automatically and log active mode.
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        if (wakePreferOffline) {
                            wakePreferOffline = false
                            WakeWordService.debugState = "Offline missing ($debug) -> online"
                            Log.w(TAG, "Offline pack unavailable ($debug); falling back to online mode")
                        } else if (wakeUseForcedLang) {
                            wakeUseForcedLang = false
                            Log.w(TAG, "Forced lang $WAKE_LANG failed in online mode ($debug); retrying without forced language")
                        }
                        scheduleWakeRetry(WAKE_ERROR_BACKOFF_MS)
                        return
                    }
                    // Errors 7 (NO_MATCH) and 11 (SERVER_DISCONNECTED): reuse same recognizer and back off 1000ms.
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                        if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
                            wakeDisconnects++
                            Log.w(TAG, "Wake SERVER_DISCONNECTED (#$wakeDisconnects, mode=$modeTag); reusing recognizer in ${WAKE_ERROR_BACKOFF_MS}ms")
                        }
                        scheduleWakeRetry(WAKE_ERROR_BACKOFF_MS)
                        return
                    }
                    else -> {
                        scheduleWakeRetry(WAKE_ERROR_BACKOFF_MS)
                    }
                }
            }
        })

        WakeWordService.startCalledCount += 1
        WakeWordService.debugState = "WAKE started ($modeTag)"
        val intent = buildRecognizerIntent(activeLang, partialResults = true, preferOffline = wakePreferOffline)
        Log.i(TAG, "WAKE startListening called (main=$isMain, mode=$modeTag, preferOffline=$wakePreferOffline, start=#${WakeWordService.startCalledCount}, lang=${WakeWordService.langMode}, #${WakeWordService.restartCount})")
        muteMusicForWake()
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            unmuteMusicFromWake()
            Log.e(TAG, "Wake startListening failed", e)
            WakeWordService.status = "error"
            WakeWordService.debugState = "Start error: ${e.message ?: e.javaClass.simpleName}"
            WakeWordService.lastError = WakeWordService.debugState
        }
    }

    private fun onWakeDetected(text: String) {
        if (wakeTriggeredForSession) return
        wakeTriggeredForSession = true
        unmuteMusicFromWake()
        Log.i(TAG, "WAKE WORD DETECTED: \"$text\" (langMode=${WakeWordService.langMode})")

        // Immediate tactile + audible confirmation BEFORE anything else.
        WakeWordService.vibrateAndBeep(activity)

        // Destroy wake recognizer completely before command listening / TTS starts.
        WakeWordService.paused = true
        WakeWordService.status = "paused"
        WakeWordService.debugState = "Wake word detected!"
        WakeWordService.partialText = ""
        destroyRecognizerInternal(resolvePendingAsEmpty = false)

        WakeWordService.wakeText = text
        WakeWordService.wakeSeq += 1L
    }

    @Command
    fun startWake(invoke: Invoke) {
        WakeWordService.entryCount += 1
        Log.i(TAG, "startWake ENTERED entry=#${WakeWordService.entryCount}")
        val args = try {
            invoke.parseArgs(WakeArgs::class.java)
        } catch (e: Exception) {
            val reason = "parseArgs failed: ${e.message ?: e.javaClass.simpleName}"
            WakeWordService.blockedReason = reason
            WakeWordService.debugState = "BLOCKED: $reason"
            Log.e(TAG, "startWake $reason", e)
            invoke.reject(reason)
            return
        }
        WakeWordService.preferredLang = if (args.lang.isBlank() || args.lang == "auto") COMMAND_LANG else args.lang
        if (args.sensitivity.isNotBlank()) {
            WakeWordService.setSensitivity(activity, args.sensitivity)
        } else {
            WakeWordService.loadSensitivity(activity)
        }
        WakeWordService.enabled = true
        WakeWordService.blockedReason = ""

        val missing = mutableListOf<String>()
        if (!hasRecordAudioPermission()) missing.add("microphone")
        if (!hasNotificationsPermission()) missing.add("notifications")

        if (missing.isNotEmpty() && args.requestPermissions) {
            WakeWordService.blockedReason = "requesting ${missing.joinToString()}"
            WakeWordService.debugState = "Requesting ${missing.joinToString()}..."
            Log.i(TAG, "Requesting permissions at toggle ON: $missing")
            requestPermissionForAliases(missing.toTypedArray(), invoke, "wakePermissionsAnswered")
            return
        }
        if (!hasRecordAudioPermission()) {
            // Do NOT prompt at app start: wait until the user toggles wake ON.
            WakeWordService.blockedReason = "RECORD_AUDIO not granted (toggle ON to allow)"
            WakeWordService.status = "no_permission"
            WakeWordService.debugState = "Tap Wake toggle to grant permissions"
            invoke.resolve(buildWakeStatusJson())
            return
        }
        WakeWordService.status = "starting"
        WakeWordService.debugState = "Starting Vosk..."
        startWakeInternal()
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun setWakeSensitivity(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(WakeSensitivityArgs::class.java)
        } catch (_: Exception) {
            WakeSensitivityArgs()
        }
        WakeWordService.setSensitivity(activity, args.sensitivity)
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun wakeCalibration(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(WakeCalibrationArgs::class.java)
        } catch (_: Exception) {
            WakeCalibrationArgs()
        }
        val action = args.action.trim().lowercase(Locale.ROOT)
        activity.runOnUiThread {
            when (action) {
                "ultron", "noise" -> {
                    if (!hasRecordAudioPermission()) {
                        invoke.reject("RECORD_AUDIO permission required")
                        return@runOnUiThread
                    }
                    // Stop any command recognizer so Vosk owns the mic exclusively during calibration.
                    destroyRecognizerInternal(resolvePendingAsEmpty = true, doneReason = "calibration")
                    WakeWordService.startCalibration(activity, action)
                }
                "apply" -> WakeWordService.applyCalibrationThreshold(activity)
                "reset" -> WakeWordService.resetCalibration(activity)
                else -> WakeWordService.stopCalibration(activity)
            }
            invoke.resolve(buildWakeStatusJson())
        }
    }

    @PermissionCallback
    private fun wakePermissionsAnswered(invoke: Invoke) {
        if (hasRecordAudioPermission()) {
            startWakeInternal()
        } else {
            Log.w(TAG, "RECORD_AUDIO denied; wake service cannot start")
            WakeWordService.blockedReason = "RECORD_AUDIO denied"
            WakeWordService.status = "no_permission"
            WakeWordService.debugState = "Error 9 INSUFFICIENT_PERMISSIONS"
            WakeWordService.lastError = "Error 9 INSUFFICIENT_PERMISSIONS"
        }
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun stopWake(invoke: Invoke) {
        activity.runOnUiThread {
            unmuteMusicFromWake()
            clearPendingRetry()
            if (recognizerMode == RecognizerMode.WAKE) {
                destroyRecognizerInternal(resolvePendingAsEmpty = false)
            }
            WakeWordService.stop(activity)
            invoke.resolve(buildWakeStatusJson())
        }
    }

    @Command
    fun pauseWake(invoke: Invoke) {
        activity.runOnUiThread {
            pauseWakeInternal(destroyRecognizer = true)
            invoke.resolve(buildWakeStatusJson())
        }
    }

    @Command
    fun resumeWake(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ResumeWakeArgs::class.java)
        } catch (_: Exception) {
            ResumeWakeArgs()
        }
        val reason = args.reason.ifBlank { "tts_done" }
        val cooldownMs = if (reason == "tts_done") TTS_DONE_COOLDOWN_MS else HANDOFF_RESUME_MS
        activity.runOnUiThread {
            if (WakeWordService.enabled && speaking.isEmpty() && pending == null) {
                WakeWordService.forceResumeToWake(activity, reason, cooldownMs)
            } else {
                val skipReason = "resume skip ($reason): enabled=${WakeWordService.enabled}, pending=${pending != null}, state=$state, speaking=${speaking.size}"
                WakeWordService.blockedReason = skipReason
                Log.w(TAG, skipReason)
            }
            invoke.resolve(buildWakeStatusJson())
        }
    }

    @Command
    fun wakeStatus(invoke: Invoke) {
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun batteryStatus(invoke: Invoke) {
        val out = JSObject()
        out.put("ignoring", WakeWordService.isIgnoringBatteryOptimizations(activity))
        invoke.resolve(out)
    }

    @Command
    fun requestBatteryOptimization(invoke: Invoke) {
        activity.runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !WakeWordService.isIgnoringBatteryOptimizations(activity)) {
                try {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${activity.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    Log.w(TAG, "Direct battery optimization prompt failed; opening settings list", e)
                    try {
                        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        activity.startActivity(fallback)
                    } catch (e2: Exception) {
                        invoke.reject(e2.message ?: "Unable to open battery settings")
                        return@runOnUiThread
                    }
                }
            }
            val out = JSObject()
            out.put("ignoring", WakeWordService.isIgnoringBatteryOptimizations(activity))
            invoke.resolve(out)
        }
    }

    @Command
    fun requestExactAlarm(invoke: Invoke) {
        activity.runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !ReminderDebugLog.canScheduleExactAlarms(activity)) {
                try {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:${activity.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    Log.w(TAG, "ACTION_REQUEST_SCHEDULE_EXACT_ALARM failed; opening app details", e)
                    try {
                        val fallback = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${activity.packageName}")
                        ).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        activity.startActivity(fallback)
                    } catch (e2: Exception) {
                        invoke.reject(e2.message ?: "Unable to open exact alarm settings")
                        return@runOnUiThread
                    }
                }
            }
            val out = JSObject()
            out.put("granted", ReminderDebugLog.canScheduleExactAlarms(activity))
            invoke.resolve(out)
        }
    }

    @Command
    fun routeLocal(invoke: Invoke) {
        val args = invoke.parseArgs(RouteLocalArgs::class.java)
        val src = args.source.ifBlank { "typed" }
        val result = LocalCommandRouter.route(
            activity,
            args.text,
            source = src,
            prevUserText = args.prevUserText.ifBlank { null }
        )
        val out = JSObject()
        if (result == null) {
            val debugLog = LocalCommandRouter.buildTurnDebugLog(
                context = activity,
                source = src,
                rawText = args.text,
                intent = "none",
                scheduled = false,
                action = "llm",
            )
            Log.i(TAG, debugLog)
            if (src == "mic") {
                ReminderDebugLog.append(activity, debugLog)
                LocalActivityLog.append(activity, "cmd_none", debugLog)
            }
            out.put("handled", false)
            out.put("intent", "none")
            out.put("log", debugLog)
        } else {
            out.put("handled", true)
            out.put("intent", result.intent)
            out.put("reply", result.reply)
            out.put("speechReply", result.speechReply.ifBlank { result.reply })
            out.put("log", result.log)
        }
        invoke.resolve(out)
    }

    @Command
    fun memoryPrompt(invoke: Invoke) {
        val out = JSObject()
        out.put("prompt", LongTermMemory.formatForSystemPrompt(activity))
        out.put("count", LongTermMemory.count(activity))
        out.put("itemsJson", LongTermMemory.itemsJson(activity).toString())
        invoke.resolve(out)
    }

    @Command
    fun convContext(invoke: Invoke) {
        val out = JSObject()
        out.put("currentTopic", ConversationContext.getCurrentTopic(activity))
        out.put("historyJson", ConversationContext.readHistory(activity).toString())
        invoke.resolve(out)
    }

    @Command
    fun convRecordTurn(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ConvTurnArgs::class.java)
        } catch (_: Exception) {
            ConvTurnArgs()
        }
        ConversationContext.recordTurn(activity, args.user, args.assistant)
        val out = JSObject()
        out.put("currentTopic", ConversationContext.getCurrentTopic(activity))
        invoke.resolve(out)
    }

    @Command
    fun convClear(invoke: Invoke) {
        ConversationContext.clear(activity)
        invoke.resolve()
    }

    @Command
    fun planMedia(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(MediaTextArgs::class.java)
        } catch (_: Exception) {
            MediaTextArgs()
        }
        val text = args.text
        Thread {
            val plan = try {
                MediaPlayerHelper.planMedia(activity, text)
            } catch (e: Exception) {
                Log.w(TAG, "planMedia failed: ${e.message}")
                null
            }
            val out = JSObject()
            if (plan == null) {
                out.put("handled", false)
            } else {
                out.put("handled", true)
                out.put("app", plan.app)
                out.put("query", plan.query)
                out.put("display", plan.display)
                out.put("confirmText", plan.confirmText)
                out.put("videoId", plan.videoId)
                out.put("url", plan.url)
                out.put("notInstalled", plan.notInstalled)
                out.put("offerYoutube", plan.offerYoutube)
                out.put("log", plan.log)
                out.put("correctedText", plan.correctedText)
                if (plan.log.isNotEmpty()) ReminderDebugLog.append(activity, plan.log)
            }
            invoke.resolve(out)
        }.start()
    }

    @Command
    fun launchMedia(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(LaunchMediaArgs::class.java)
        } catch (_: Exception) {
            LaunchMediaArgs()
        }
        Thread {
            val result = MediaPlayerHelper.launchWithResult(
                activity,
                args.app,
                args.query,
                args.videoId,
                args.url,
                hasWindowFocus = { activity.hasWindowFocus() }
            )
            val out = JSObject()
            out.put("launched", result.launched)
            out.put("foregroundConfirmed", result.foregroundConfirmed)
            out.put("intentUri", result.intentUri)
            out.put("error", result.error)
            out.put("spokenText", result.spokenText)
            out.put("log", result.log)
            out.put("needsOverlayPermission", result.needsOverlayPermission)
            invoke.resolve(out)
        }.start()
    }

    @Command
    fun appInfo(invoke: Invoke) {
        val out = JSObject()
        try {
            @Suppress("DEPRECATION")
            val pi = activity.packageManager.getPackageInfo(activity.packageName, 0)
            val versionName = pi.versionName ?: "1.0.6"
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
            out.put("packageName", activity.packageName)
            out.put("versionName", versionName)
            out.put("versionCode", versionCode)
        } catch (e: Exception) {
            out.put("packageName", activity.packageName)
            out.put("versionName", "unknown")
            out.put("versionCode", 0L)
        }
        invoke.resolve(out)
    }

    @Command
    fun openUpdateUrl(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(OpenUrlArgs::class.java)
        } catch (_: Exception) {
            OpenUrlArgs()
        }
        val url = args.url.trim()
        if (!url.startsWith("https://github.com/haritrader25-source/OpenUltron/")) {
            invoke.reject("Blocked non-OpenUltron update URL")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            invoke.resolve(JSObject().put("opened", true))
        } catch (e: Exception) {
            invoke.reject("Could not open browser: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Command
    fun exportBackup(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExportBackupArgs::class.java)
        } catch (_: Exception) {
            ExportBackupArgs()
        }
        Thread {
            val (versionName, versionCode) = try {
                @Suppress("DEPRECATION")
                val pi = activity.packageManager.getPackageInfo(activity.packageName, 0)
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
            val res = AppBackup.exportToDownloads(activity, args.localStorageJson, versionName, versionCode)
            val out = JSObject()
            out.put("saved", res.saved)
            out.put("location", res.location)
            out.put("filename", res.filename)
            out.put("json", res.json)
            out.put("error", res.error)
            invoke.resolve(out)
        }.start()
    }

    @Command
    fun importBackup(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ImportBackupArgs::class.java)
        } catch (_: Exception) {
            ImportBackupArgs()
        }
        Thread {
            val res = AppBackup.importFromJson(activity, args.json)
            val out = JSObject()
            out.put("ok", res.ok)
            out.put("summary", res.summary)
            out.put("localStorageJson", res.localStorageJson)
            out.put("error", res.error)
            invoke.resolve(out)
        }.start()
    }

    @Command
    fun backupStatus(invoke: Invoke) {
        invoke.resolve(JSObject(AppBackup.getStatusJson(activity).toString()))
    }

    @Command
    fun backupPickFolder(invoke: Invoke) {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }
            activity.startActivityForResult(intent, MainActivity.REQ_PICK_BACKUP_FOLDER)
            invoke.resolve(JSObject().put("launched", true))
        } catch (e: Exception) {
            invoke.reject("Could not open folder picker: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Command
    fun backupAutoDaily(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExportBackupArgs::class.java)
        } catch (_: Exception) {
            ExportBackupArgs()
        }
        Thread {
            val res = AppBackup.maybeRunDailyAutoBackup(activity, args.localStorageJson)
            val out = JSObject()
            out.put("ran", res != null)
            out.put("saved", res?.saved ?: false)
            out.put("location", res?.location ?: "")
            invoke.resolve(out)
        }.start()
    }

    @Command
    fun localActivityLog(invoke: Invoke) {
        invoke.resolve(JSObject().put("itemsJson", LocalActivityLog.readJson(activity)))
    }

    @Command
    fun localActivityClear(invoke: Invoke) {
        LocalActivityLog.clear(activity)
        invoke.resolve()
    }

    @Command
    fun requestOverlayPermission(invoke: Invoke) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(activity)) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${activity.packageName}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(intent)
            } catch (_: Exception) {}
        }
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(activity)
        invoke.resolve(JSObject().put("granted", granted))
    }

    @Command
    fun overlayStatus(invoke: Invoke) {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(activity)
        invoke.resolve(JSObject().put("granted", granted))
    }

    @Command
    fun openAppInfo(invoke: Invoke) {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            invoke.resolve(JSObject().put("opened", true))
        } catch (e: Exception) {
            invoke.reject("Could not open app info: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Command
    fun dailyBriefingGet(invoke: Invoke) {
        Thread {
            val raw = DailyBriefing.generate(activity)
            invoke.resolve(
                JSObject()
                    .put("text", raw)
                    .put("speech", ManglishDisplay.toSpeechMalayalam(raw))
            )
        }.start()
    }

    @Command
    fun dailyBriefingConfigGet(invoke: Invoke) {
        invoke.resolve(JSObject(DailyBriefing.getConfigJson(activity).toString()))
    }

    @Command
    fun dailyBriefingConfigSet(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(BriefingConfigArgs::class.java)
        } catch (_: Exception) {
            BriefingConfigArgs()
        }
        DailyBriefing.saveConfig(
            activity,
            args.city,
            args.earningsTarget,
            args.includeWeather,
            args.includeReminders,
            args.includeEarnings,
            args.includeNews
        )
        invoke.resolve(JSObject(DailyBriefing.getConfigJson(activity).toString()))
    }

    @Command
    fun expensesList(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExpenseListArgs::class.java)
        } catch (_: Exception) {
            ExpenseListArgs()
        }
        val month = args.month.ifBlank { ExpenseStore.currentMonthStr() }
        invoke.resolve(JSObject(ExpenseStore.monthlySummaryJson(activity, month).toString()))
    }

    @Command
    fun expensesAdd(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExpenseAddArgs::class.java)
        } catch (_: Exception) {
            ExpenseAddArgs()
        }
        if (args.amount <= 0.0) {
            invoke.reject("Amount must be greater than 0")
            return
        }
        val item = ExpenseStore.add(activity, args.amount, args.category, args.note, args.date, args.type)
        invoke.resolve(JSObject().put("ok", true).put("id", item.id).put("category", item.category).put("type", item.type))
    }

    @Command
    fun expensesUpdate(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExpenseUpdateArgs::class.java)
        } catch (_: Exception) {
            ExpenseUpdateArgs()
        }
        val ok = ExpenseStore.update(
            activity,
            args.id,
            args.amount,
            args.category,
            args.note,
            args.date,
            qty = args.qty.takeIf { it >= 0.0 },
            ts = args.ts.takeIf { it > 0L },
            type = args.type.takeIf { it.isNotBlank() },
        )
        invoke.resolve(JSObject().put("ok", ok))
    }

    @Command
    fun expensesDelete(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExpenseDeleteArgs::class.java)
        } catch (_: Exception) {
            ExpenseDeleteArgs()
        }
        val ok = ExpenseStore.delete(activity, args.id)
        invoke.resolve(JSObject().put("ok", ok))
    }

    @Command
    fun expensesClear(invoke: Invoke) {
        val deleted = ExpenseStore.clearAll(activity)
        invoke.resolve(JSObject().put("ok", true).put("deleted", deleted))
    }

    @Command
    fun expenseRatesGet(invoke: Invoke) {
        val arr = ExpenseStore.getItemRatesJson(activity)
        invoke.resolve(JSObject().put("rates", arr.toString()))
    }

    @Command
    fun expenseRatesSet(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExpenseRatesArgs::class.java)
        } catch (_: Exception) {
            ExpenseRatesArgs()
        }
        val saved = ExpenseStore.setItemRatesFromJson(activity, args.ratesJson)
        invoke.resolve(JSObject().put("ok", true).put("rates", saved.toString()))
    }

    @Command
    fun accountBalanceGet(invoke: Invoke) {
        invoke.resolve(JSObject(ExpenseStore.getAccountBalanceJson(activity).toString()))
    }

    @Command
    fun accountBalanceSet(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(AccountBalanceSetArgs::class.java)
        } catch (_: Exception) {
            AccountBalanceSetArgs()
        }
        if (!args.amount.isFinite() || args.amount < 0.0) {
            invoke.reject("Balance must be 0 or greater")
            return
        }
        if (args.mode.equals("add", ignoreCase = true)) {
            ExpenseStore.addAccountBalance(activity, args.amount, "ui_add")
        } else {
            ExpenseStore.setAccountBalance(activity, args.amount, "ui_edit")
        }
        invoke.resolve(JSObject(ExpenseStore.getAccountBalanceJson(activity).toString()))
    }

    @Command
    fun debtsList(invoke: Invoke) {
        invoke.resolve(JSObject(DebtStore.summaryJson(activity).toString()))
    }

    @Command
    fun debtsAdd(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(DebtAddArgs::class.java)
        } catch (_: Exception) {
            DebtAddArgs()
        }
        if (args.person.isBlank()) {
            invoke.reject("Person name is required")
            return
        }
        if (!args.amount.isFinite() || args.amount <= 0.0) {
            invoke.reject("Amount must be greater than 0")
            return
        }
        DebtStore.add(activity, args.person, args.direction, args.amount, args.note)
        invoke.resolve(JSObject(DebtStore.summaryJson(activity).toString()))
    }

    @Command
    fun debtsUpdate(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(DebtUpdateArgs::class.java)
        } catch (_: Exception) {
            DebtUpdateArgs()
        }
        if (args.id.isBlank()) {
            invoke.reject("Debt id is required")
            return
        }
        DebtStore.update(
            activity,
            id = args.id,
            person = args.person.takeIf { it.isNotBlank() },
            direction = args.direction.takeIf { it.isNotBlank() },
            amount = args.amount.takeIf { it > 0.0 },
            remaining = args.remaining.takeIf { it >= 0.0 },
            note = args.note,
            settled = when (args.settled.trim().lowercase(java.util.Locale.ROOT)) {
                "true" -> true
                "false" -> false
                else -> null
            },
        )
        invoke.resolve(JSObject(DebtStore.summaryJson(activity).toString()))
    }

    @Command
    fun debtsSettle(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(DebtIdArgs::class.java)
        } catch (_: Exception) {
            DebtIdArgs()
        }
        if (args.id.isNotBlank()) {
            DebtStore.settleById(activity, args.id)
        }
        invoke.resolve(JSObject(DebtStore.summaryJson(activity).toString()))
    }

    @Command
    fun debtsDelete(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(DebtIdArgs::class.java)
        } catch (_: Exception) {
            DebtIdArgs()
        }
        if (args.id.isNotBlank()) {
            DebtStore.delete(activity, args.id)
        }
        invoke.resolve(JSObject(DebtStore.summaryJson(activity).toString()))
    }

    @Command
    fun expenseSpokenSummary(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ExpenseListArgs::class.java)
        } catch (_: Exception) {
            ExpenseListArgs()
        }
        val month = args.month.ifBlank { ExpenseStore.currentMonthStr() }
        val raw = ExpenseStore.spokenMonthlySummary(activity, useMl = true, monthPrefix = month)
        invoke.resolve(
            JSObject()
                .put("text", raw)
                .put("speech", ManglishDisplay.toSpeechMalayalam(raw))
                .put("month", month)
        )
    }

    @Command
    fun remindersList(invoke: Invoke) {
        invoke.resolve(JSObject().put("itemsJson", LocalCommandRouter.getPendingRemindersJson(activity)))
    }

    @Command
    fun remindersCancel(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(AlarmIdArgs::class.java)
        } catch (_: Exception) {
            AlarmIdArgs()
        }
        val ok = LocalCommandRouter.cancelReminderById(activity, args.id)
        invoke.resolve(JSObject().put("ok", ok))
    }

    @Command
    fun offlineAlarmStatus(invoke: Invoke) {
        WakeUpService.checkOfflineAlarmReadiness(activity, if (ttsReady) tts else null) { json ->
            invoke.resolve(JSObject(json.toString()))
        }
    }

    @Command
    fun timerStatus(invoke: Invoke) {
        invoke.resolve(JSObject(TimerStore.statusJson(activity).toString()))
    }

    @Command
    fun timerCancel(invoke: Invoke) {
        val cancelled = TimerStore.cancel(activity)
        invoke.resolve(JSObject().put("ok", cancelled))
    }

    @Command
    fun notifReaderStatus(invoke: Invoke) {
        invoke.resolve(JSObject(UltronNotificationListener.getConfigJson(activity).toString()))
    }

    @Command
    fun notifReaderOpenSettings(invoke: Invoke) {
        try {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            invoke.resolve(JSObject().put("opened", true))
        } catch (e: Exception) {
            invoke.reject("Could not open notification settings: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Command
    fun notifReaderSetConfig(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(NotifReaderConfigArgs::class.java)
        } catch (_: Exception) {
            NotifReaderConfigArgs()
        }
        UltronNotificationListener.saveConfig(
            activity,
            args.enabled,
            args.readWhatsApp,
            args.readCalls,
            args.readSms,
            args.muteDuringCall,
            args.perAppJson
        )
        invoke.resolve(JSObject(UltronNotificationListener.getConfigJson(activity).toString()))
    }

    @Command
    fun updateConfigGet(invoke: Invoke) {
        invoke.resolve(JSObject(UpdateManager.getConfigJson(activity).toString()))
    }

    @Command
    fun updateConfigSet(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(UpdateConfigArgs::class.java)
        } catch (_: Exception) {
            UpdateConfigArgs()
        }
        invoke.resolve(JSObject(UpdateManager.saveConfig(activity, args.workerUrl, args.password).toString()))
    }

    @Command
    fun updateCheck(invoke: Invoke) {
        Thread {
            invoke.resolve(JSObject(UpdateManager.checkLatest(activity).toString()))
        }.start()
    }

    @Command
    fun updateStartDownload(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(UpdateDownloadArgs::class.java)
        } catch (_: Exception) {
            UpdateDownloadArgs()
        }
        UpdateManager.startDownloadAndInstall(activity, args.assetId, args.apkName, args.expectedSize, args.localStorageJson)
        invoke.resolve(JSObject(UpdateManager.getStatusJson(activity).toString()))
    }

    @Command
    fun updateStatus(invoke: Invoke) {
        invoke.resolve(JSObject(UpdateManager.getStatusJson(activity).toString()))
    }

    @Command
    fun updateRequestInstallPermission(invoke: Invoke) {
        UpdateManager.openInstallPermissionSettings(activity)
        invoke.resolve(JSObject().put("canInstall", UpdateManager.canInstallPackages(activity)))
    }

    @Command
    fun consumeLockedChat(invoke: Invoke) {
        val items = LockedChatHistory.drain(activity)
        val out = JSObject()
        out.put("itemsJson", items.toString())
        invoke.resolve(out)
    }

    @Command
    fun listen(invoke: Invoke) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", invoke, "micAnswered")
            return
        }
        startListening(invoke)
    }

    @PermissionCallback
    private fun micAnswered(invoke: Invoke) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) startListening(invoke)
        else invoke.reject("Microphone permission denied")
    }

    private fun startListening(invoke: Invoke) {
        val args = invoke.parseArgs(ListenArgs::class.java)
        activity.runOnUiThread {
            if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
                Log.e(TAG, "SpeechRecognizer is not available on this device")
                setState(VoiceState.IDLE)
                invoke.reject("This phone has no speech recognizer")
                return@runOnUiThread
            }
            if (state == VoiceState.SPEAKING || speaking.isNotEmpty()) {
                Log.w(TAG, "Refusing to start listening while speaking (state=$state, speaking=${speaking.size})")
                val out = JSObject()
                out.put("text", "")
                out.put("done", true)
                out.put("reason", "speaking")
                invoke.resolve(out)
                return@runOnUiThread
            }

            val hadActiveWake = recognizerMode == RecognizerMode.WAKE || recognizer != null || WakeWordService.running
            // Mic button priority: pause Vosk (and destroy any legacy recognizer),
            // wait 300ms for the microphone to release, then start the mic recognizer.
            pauseWakeInternal(destroyRecognizer = true)
            destroyRecognizerInternal(resolvePendingAsEmpty = true, doneReason = "replaced")

            disconnects = 0
            currentListenFromWake = args.fromWake
            commandSpeechDetected = false
            lastCommandPartial = ""
            clearPostSpeechTimeout()
            clearWakeNoCommandTimeout()
            pending = invoke
            recognizerMode = RecognizerMode.COMMAND
            setState(VoiceState.LISTENING)
            if (WakeWordService.enabled) {
                WakeWordService.enterCommand(activity)
            }
            val delayMs = if (hadActiveWake) MIC_HANDOFF_DELAY_MS else 0L
            if (delayMs > 0L) {
                Log.i(TAG, "Destroyed previous recognizer; starting mic recognizer in ${delayMs}ms (lang=${args.lang}, fromWake=${args.fromWake})")
                val runnable = Runnable {
                    retryRunnable = null
                    if (pending === invoke && recognizerMode == RecognizerMode.COMMAND && state == VoiceState.LISTENING && speaking.isEmpty()) {
                        begin(invoke, args.lang)
                    }
                }
                retryRunnable = runnable
                mainHandler.postDelayed(runnable, delayMs)
            } else {
                begin(invoke, args.lang)
            }
        }
    }

    /** Resolve a waiting listen once with what was heard ("" means stopped or no speech). */
    private fun answer(invoke: Invoke?, text: String, nextState: VoiceState = VoiceState.IDLE) {
        if (invoke == null || pending !== invoke) return
        clearPendingRetry()
        clearPostSpeechTimeout()
        clearWakeNoCommandTimeout()
        currentListenFromWake = false
        commandSpeechDetected = false
        lastCommandPartial = ""
        WakeWordService.clearCommandWatchdog()
        pending = null
        recognizerMode = RecognizerMode.NONE
        disconnects = 0
        setState(nextState)
        val out = JSObject()
        out.put("text", text)
        invoke.resolve(out)
    }

    private fun fail(invoke: Invoke, error: Int, detail: String? = null) {
        if (pending !== invoke) return
        destroyRecognizerInternal(resolvePendingAsEmpty = false)
        WakeWordService.clearCommandWatchdog()
        disconnects = 0
        setState(VoiceState.IDLE)
        val name = recognizerErrorName(error)
        val msg = when {
            detail != null -> detail
            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                "Your phone's speech service isn't answering. Tap the core to try again."
            error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "Speech recognizer language unavailable ($name / $error). Check voice input language packs."
            else -> "Speech recognizer error $name ($error)"
        }
        Log.e(TAG, "listen failed: $msg")
        invoke.reject(msg)
    }

    // One recognizer at a time, created and started strictly on the main thread with Activity context.
    private fun begin(invoke: Invoke, lang: String) {
        if (pending !== invoke || recognizerMode != RecognizerMode.COMMAND || state != VoiceState.LISTENING || speaking.isNotEmpty()) {
            Log.i(TAG, "begin() aborted (pendingMatch=${pending === invoke}, mode=$recognizerMode, state=$state, speaking=${speaking.size})")
            return
        }
        val recognitionLanguage = if (lang == "auto" || lang.isBlank()) COMMAND_LANG else lang
        val fromWake = currentListenFromWake
        val r = getOrCreateRecognizer()
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                if (pending !== invoke || recognizer !== r || recognizerMode != RecognizerMode.COMMAND) return
                clearPostSpeechTimeout()
                clearWakeNoCommandTimeout()
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
                if (text.isEmpty()) {
                    val partial = lastCommandPartial.trim()
                    if (commandSpeechDetected && partial.isNotEmpty()) {
                        Log.i(TAG, "Command onResults empty; using last partial (len=${partial.length})")
                        WakeWordService.lastHeard = partial
                        answer(invoke, partial, nextState = VoiceState.THINKING)
                        return
                    }
                    val reason = if (fromWake) "wake_timeout" else "timeout"
                    Log.i(TAG, "Command recognizer returned empty result (lang=$recognitionLanguage); finishing -> WAKE ($reason)")
                    finishCommandTimeout(invoke, reason, scheduleWakeResume = true)
                    return
                }
                Log.i(TAG, "Recognizer onResults (lang=$recognitionLanguage, len=${text.length})")
                WakeWordService.lastHeard = text
                answer(invoke, text, nextState = VoiceState.THINKING)
            }
            override fun onError(error: Int) {
                // A dropped recognizer may send more errors after its first: those are not about the new one.
                if (pending !== invoke || recognizer !== r || recognizerMode != RecognizerMode.COMMAND) return
                clearWakeNoCommandTimeout()
                val name = recognizerErrorName(error)
                when (error) {
                    // Finish cleanly back to WAKE on silence/no-match/timeout (do not loop forever).
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        clearPostSpeechTimeout()
                        val partial = lastCommandPartial.trim()
                        if (commandSpeechDetected && partial.isNotEmpty()) {
                            Log.i(TAG, "Command onError $name ($error) after speech; delivering partial (len=${partial.length})")
                            WakeWordService.lastHeard = partial
                            answer(invoke, partial, nextState = VoiceState.THINKING)
                            return
                        }
                        val reason = if (fromWake) "wake_timeout" else "timeout"
                        Log.i(TAG, "Command onError $name ($error) lang=$recognitionLanguage; finishing -> WAKE ($reason)")
                        finishCommandTimeout(invoke, reason, scheduleWakeResume = true)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        Log.w(TAG, "Command onError $name ($error) lang=$recognitionLanguage; destroying and restarting in ${MIC_HANDOFF_DELAY_MS}ms")
                        try { recognizer?.cancel() } catch (_: Exception) {}
                        try { recognizer?.destroy() } catch (_: Exception) {}
                        recognizer = null
                        scheduleRetry(invoke, lang, MIC_HANDOFF_DELAY_MS)
                    }
                    // Do not silently restart forever on client or permission errors.
                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        WakeWordService.lastError = formatErrorDebug(error)
                        Log.e(TAG, "Recognizer onError $name ($error) lang=$recognitionLanguage")
                        fail(invoke, error, formatErrorDebug(error))
                    }
                    // The recognition service went away: start over with a fresh one, a few times.
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                        try { recognizer?.destroy() } catch (_: Exception) {}
                        recognizer = null
                        disconnects++
                        Log.w(
                            TAG,
                            "Recognizer onError $name ($error) lang=$recognitionLanguage disconnects=$disconnects/$MAX_DISCONNECTS"
                        )
                        if (disconnects <= MAX_DISCONNECTS) {
                            scheduleRetry(invoke, lang, 600L * disconnects)
                        } else {
                            WakeWordService.lastError = formatErrorDebug(error)
                            fail(invoke, error)
                        }
                    }
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        WakeWordService.lastError = formatErrorDebug(error)
                        Log.e(TAG, "Recognizer onError $name ($error) lang=$recognitionLanguage")
                        fail(invoke, error)
                    }
                    else -> {
                        WakeWordService.lastError = formatErrorDebug(error)
                        Log.e(TAG, "Recognizer onError $name ($error) lang=$recognitionLanguage")
                        fail(invoke, error)
                    }
                }
            }
            override fun onReadyForSpeech(params: Bundle?) {
                if (recognizer !== r || recognizerMode != RecognizerMode.COMMAND) return
                Log.d(TAG, "Command recognizer ready (lang=$recognitionLanguage, fromWake=$fromWake)")
            }
            override fun onBeginningOfSpeech() {
                if (recognizer !== r || recognizerMode != RecognizerMode.COMMAND) return
                commandSpeechDetected = true
                clearWakeNoCommandTimeout()
                WakeWordService.speechFired = true
                WakeWordService.clearCommandWatchdog()
                Log.d(TAG, "Command speech detected")
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (recognizer !== r || recognizerMode != RecognizerMode.COMMAND) return
                WakeWordService.rmsDb = rmsdB
                WakeWordService.rmsCount += 1
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (pending !== invoke || recognizer !== r || recognizerMode != RecognizerMode.COMMAND) return
                if (commandSpeechDetected) {
                    armPostSpeechTimeout(invoke, POST_SPEECH_FINAL_GRACE_MS)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (pending !== invoke || recognizer !== r || recognizerMode != RecognizerMode.COMMAND) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    ?: ""
                if (text.isNotEmpty()) {
                    commandSpeechDetected = true
                    clearWakeNoCommandTimeout()
                    WakeWordService.speechFired = true
                    WakeWordService.clearCommandWatchdog()
                    lastCommandPartial = text
                    WakeWordService.partialText = text
                    armPostSpeechTimeout(invoke, POST_SPEECH_FINAL_GRACE_MS)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        Log.i(TAG, "startListening(lang=$recognitionLanguage, command=true, fromWake=$fromWake, silence=${COMMAND_SILENCE_COMPLETE_MS}ms)")
        r.startListening(buildRecognizerIntent(recognitionLanguage, partialResults = true, isCommand = true))
        if (fromWake) {
            clearWakeNoCommandTimeout()
            val sleepTask = Runnable {
                wakeNoCommandRunnable = null
                if (pending !== invoke || recognizerMode != RecognizerMode.COMMAND || commandSpeechDetected) return@Runnable
                Log.i(TAG, "wake:no_command_sleep (3s) -> WAKE")
                WakeWordService.lastScoreLog = "wake:no_command_sleep (3s)"
                finishCommandTimeout(invoke, "wake_timeout", scheduleWakeResume = true)
            }
            wakeNoCommandRunnable = sleepTask
            mainHandler.postDelayed(sleepTask, WAKE_NO_COMMAND_TIMEOUT_MS)
        }
    }

    private fun findMalayalamVoice(t: TextToSpeech): Voice? {
        val voices = try {
            t.voices.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to list TTS voices", e)
            return null
        }
        return voices
            .filter { it.locale.language.equals("ml", ignoreCase = true) }
            .sortedWith(
                compareByDescending<Voice> { it.locale.country.equals("IN", ignoreCase = true) }
                    .thenBy { it.isNetworkConnectionRequired }
                    .thenByDescending { it.quality }
            )
            .firstOrNull()
    }

    private fun applyMalayalamLocale(t: TextToSpeech): Boolean {
        val result = t.setLanguage(MALAYALAM_LOCALE)
        Log.i(TAG, "setLanguage(ml-IN) -> ${ttsLangResultName(result)} ($result) engine=${t.defaultEngine}")
        if (result < TextToSpeech.LANG_AVAILABLE) {
            Log.w(
                TAG,
                "setLanguage(ml-IN) failed with ${ttsLangResultName(result)} ($result); trying tts.voices lookup"
            )
            val voice = findMalayalamVoice(t)
            if (voice != null) {
                val voiceResult = t.setVoice(voice)
                Log.i(TAG, "setVoice(${voice.name}, locale=${voice.locale}) -> $voiceResult")
                if (voiceResult == TextToSpeech.SUCCESS) return true
            } else {
                val available = try {
                    t.voices.orEmpty().map { it.locale.toLanguageTag() }.distinct().sorted().joinToString()
                } catch (_: Exception) {
                    "unavailable"
                }
                Log.w(TAG, "No Malayalam voice found in tts.voices. Available locales: $available")
            }
            return false
        }

        // setLanguage succeeded, but explicitly pick an ml-IN/ml voice if the active voice didn't switch.
        if (t.voice?.locale?.language?.equals("ml", ignoreCase = true) != true) {
            val voice = findMalayalamVoice(t)
            if (voice != null) {
                val voiceResult = t.setVoice(voice)
                Log.i(TAG, "Selected ml voice ${voice.name} after setLanguage($result): $voiceResult")
            }
        }
        return true
    }

    @Command
    fun speak(invoke: Invoke) {
        val args = invoke.parseArgs(SpeakArgs::class.java)
        val t = tts
        if (t == null || !ttsReady) {
            Log.e(TAG, "speak() rejected: Text-to-speech is not ready")
            invoke.reject("Text-to-speech is not ready")
            return
        }
        if (args.text.isBlank()) {
            invoke.resolve()
            return
        }

        activity.runOnUiThread {
            // Strictly pause wake listener, unmute STREAM_MUSIC, and destroy any active recognizer before speaking.
            unmuteMusicFromWake()
            pauseWakeInternal(destroyRecognizer = true)
            destroyRecognizerInternal(resolvePendingAsEmpty = true, doneReason = "speaking")

            val requested = if (args.lang == "auto" || args.lang.isBlank()) null else Locale.forLanguageTag(args.lang)
            if (requested != null && requested.language.equals("en", ignoreCase = true)) {
                englishLocale = requested
            }

            val isMalayalam = isMalayalamText(args.text) || ManglishDisplay.isMalayalamOrManglish(args.text)
            val ttsText = if (isMalayalam) ManglishDisplay.toSpeechMalayalam(args.text) else args.text
            if (isMalayalam) {
                val applied = applyMalayalamLocale(t)
                if (!applied) {
                    Log.w(
                        TAG,
                        "Falling back to $englishLocale because Malayalam TTS is unavailable on engine=${t.defaultEngine}"
                    )
                    val fallbackResult = t.setLanguage(englishLocale)
                    Log.i(TAG, "Fallback setLanguage($englishLocale) -> ${ttsLangResultName(fallbackResult)} ($fallbackResult)")
                }
            } else {
                val target = if (requested != null && !requested.language.equals("ml", ignoreCase = true)) {
                    requested
                } else {
                    englishLocale
                }
                val result = t.setLanguage(target)
                Log.i(TAG, "setLanguage($target) -> ${ttsLangResultName(result)} ($result)")
                if (result < TextToSpeech.LANG_AVAILABLE) {
                    Log.w(TAG, "setLanguage($target) failed; falling back to $englishLocale")
                    if (target != englishLocale) {
                        val fallbackResult = t.setLanguage(englishLocale)
                        Log.i(TAG, "Fallback setLanguage($englishLocale) -> ${ttsLangResultName(fallbackResult)} ($fallbackResult)")
                    }
                }
            }

            val id = UUID.randomUUID().toString()
            speaking[id] = invoke
            setState(VoiceState.SPEAKING)
            if (WakeWordService.enabled) {
                WakeWordService.enterSpeaking()
            }
            Log.i(TAG, "TTS speak() id=$id isMalayalam=$isMalayalam requestedLang=${args.lang} len=${ttsText.length} mlScript=${ManglishDisplay.hasMalayalamScript(ttsText)} voice=${t.voice?.name}")
            val speakResult = t.speak(ttsText, TextToSpeech.QUEUE_ADD, null, id)
            if (speakResult == TextToSpeech.ERROR) {
                Log.e(TAG, "TTS speak() returned ERROR for utterance $id (isMalayalam=$isMalayalam)")
                speaking.remove(id)?.resolve()
                if (speaking.isEmpty()) setState(VoiceState.IDLE)
            }
        }
    }

    @Command
    fun stop(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(StopArgs::class.java)
        } catch (_: Exception) {
            StopArgs()
        }
        val reason = args.reason.ifBlank { "manual_stop" }
        activity.runOnUiThread {
            unmuteMusicFromWake()
            destroyRecognizerInternal(resolvePendingAsEmpty = true, doneReason = reason)
            tts?.stop()
            speaking.values.forEach { it.resolve() }
            speaking.clear()
            setState(VoiceState.IDLE)
            if (args.resumeWake && WakeWordService.enabled) {
                WakeWordService.forceResumeToWake(activity, reason, HANDOFF_RESUME_MS)
            } else if (!args.resumeWake) {
                WakeWordService.clearCommandWatchdog()
            }
            invoke.resolve()
        }
    }

    @Command
    fun qr(invoke: Invoke) {
        val args = invoke.parseArgs(QrArgs::class.java)
        val gray = Base64.decode(args.gray, Base64.DEFAULT)
        val w = args.width
        if (w <= 0 || gray.size < w || gray.size > 4_000_000) return invoke.reject("Bad picture")
        val h = gray.size / w
        val out = JSObject()
        val picture = PlanarYUVLuminanceSource(gray, w, h, 0, 0, w, h, false)
        out.put("text", try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(picture))).text
        } catch (_: ReaderException) {
            "" // no code in this picture
        })
        invoke.resolve(out)
    }

    override fun onDestroy() {
        WakeWordService.onCommandWatchdog = null
        unmuteMusicFromWake()
        clearPendingRetry()
        clearPostSpeechTimeout()
        clearWakeNoCommandTimeout()
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}

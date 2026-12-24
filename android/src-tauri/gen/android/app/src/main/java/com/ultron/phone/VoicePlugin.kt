package com.ultron.phone

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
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
}

@InvokeArg
class WakeArgs {
    var lang: String = "ml-IN"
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
        private const val MAX_CONSECUTIVE_ERRORS = 4
        private const val MAX_DISCONNECTS = 3
        private const val RETRY_BACKOFF_MS = 1_000L
        private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
        private val MANGLISH_WORDS = Regex(
            "\\b(aanu|ennu|cheyyu|njan|entha|engane|illa|undu|venam|parayu)\\b",
            RegexOption.IGNORE_CASE
        )
        private val MALAYALAM_LOCALE = Locale("ml", "IN")
    }

    private enum class VoiceState { IDLE, LISTENING, THINKING, SPEAKING }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var retryRunnable: Runnable? = null
    private var pending: Invoke? = null // the listen call still waiting for a sentence
    private var disconnects = 0 // error 11s in a row, without a sentence in between
    private var consecutiveErrors = 0 // consecutive recognizer errors/empty results without speech
    private var tts: TextToSpeech? = null
    @Volatile private var state = VoiceState.IDLE
    @Volatile private var ttsReady = false
    @Volatile private var englishLocale: Locale = Locale.US
    private val speaking = ConcurrentHashMap<String, Invoke>()

    private fun setState(next: VoiceState) {
        val prev = state
        if (prev != next) {
            state = next
            Log.i(TAG, "state $prev -> $next")
        }
    }

    private fun isMalayalamText(text: String): Boolean =
        MALAYALAM_SCRIPT.containsMatchIn(text) || MANGLISH_WORDS.containsMatchIn(text)

    private fun recognizerErrorName(code: Int): String = when (code) {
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

    private fun ttsLangResultName(code: Int): String = when (code) {
        TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> "LANG_COUNTRY_VAR_AVAILABLE"
        TextToSpeech.LANG_COUNTRY_AVAILABLE -> "LANG_COUNTRY_AVAILABLE"
        TextToSpeech.LANG_AVAILABLE -> "LANG_AVAILABLE"
        TextToSpeech.LANG_MISSING_DATA -> "LANG_MISSING_DATA"
        TextToSpeech.LANG_NOT_SUPPORTED -> "LANG_NOT_SUPPORTED"
        else -> "CODE_$code"
    }

    private fun clearPendingRetry() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
    }

    /** Must run on the main thread. Stops any active recognizer or queued retry. */
    private fun cancelRecognizerInternal(resolvePendingAsEmpty: Boolean) {
        clearPendingRetry()
        recognizer?.cancel()
        val prev = pending
        if (prev != null) {
            pending = null
            if (resolvePendingAsEmpty) {
                val out = JSObject()
                out.put("text", "")
                prev.resolve(out)
            }
        }
    }

    private fun scheduleRetry(invoke: Invoke, lang: String, delayMs: Long) {
        clearPendingRetry()
        val safeDelay = delayMs.coerceAtLeast(RETRY_BACKOFF_MS)
        Log.i(TAG, "Scheduling recognizer retry in ${safeDelay}ms (lang=$lang)")
        val runnable = Runnable {
            retryRunnable = null
            if (pending === invoke && state == VoiceState.LISTENING && speaking.isEmpty()) {
                begin(invoke, lang)
            } else {
                Log.i(TAG, "Skipping scheduled retry (pendingMatch=${pending === invoke}, state=$state, speaking=${speaking.size})")
            }
        }
        retryRunnable = runnable
        mainHandler.postDelayed(runnable, safeDelay)
    }

    override fun load(webView: WebView) {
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
        put("restartCount", WakeWordService.restartCount)
        put("lastHeard", WakeWordService.lastHeard)
        put("lastError", WakeWordService.lastError)
        put("langMode", WakeWordService.langMode)
        put("permissionGranted", hasRecordAudioPermission())
        put("notificationPermissionGranted", hasNotificationsPermission())
        put("wakeSeq", WakeWordService.wakeSeq)
        put("wakeText", WakeWordService.wakeText)
    }

    @Command
    fun startWake(invoke: Invoke) {
        val args = invoke.parseArgs(WakeArgs::class.java)
        WakeWordService.preferredLang = if (args.lang.isBlank() || args.lang == "auto") "ml-IN" else args.lang
        WakeWordService.enabled = true

        val missing = mutableListOf<String>()
        if (!hasRecordAudioPermission()) missing.add("microphone")
        if (!hasNotificationsPermission()) missing.add("notifications")
        if (missing.isNotEmpty()) {
            Log.i(TAG, "Requesting permissions for wake word service: $missing")
            requestPermissionForAliases(missing.toTypedArray(), invoke, "wakePermissionsAnswered")
            return
        }
        WakeWordService.start(activity, WakeWordService.preferredLang)
        invoke.resolve(buildWakeStatusJson())
    }

    @PermissionCallback
    private fun wakePermissionsAnswered(invoke: Invoke) {
        if (hasRecordAudioPermission()) {
            WakeWordService.start(activity, WakeWordService.preferredLang)
        } else {
            Log.w(TAG, "RECORD_AUDIO denied; WakeWordService cannot start")
            WakeWordService.status = "no_permission"
            WakeWordService.lastError = "RECORD_AUDIO permission denied"
        }
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun stopWake(invoke: Invoke) {
        WakeWordService.stop(activity)
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun pauseWake(invoke: Invoke) {
        WakeWordService.pause()
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun resumeWake(invoke: Invoke) {
        if (WakeWordService.enabled && speaking.isEmpty() && pending == null) {
            WakeWordService.resume(activity)
        }
        invoke.resolve(buildWakeStatusJson())
    }

    @Command
    fun wakeStatus(invoke: Invoke) {
        invoke.resolve(buildWakeStatusJson())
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
                invoke.resolve(out)
                return@runOnUiThread
            }
            // Release mic from the background wake word service before starting command listening.
            WakeWordService.pause()
            if (pending != null || retryRunnable != null) {
                cancelRecognizerInternal(resolvePendingAsEmpty = true)
            }
            consecutiveErrors = 0
            disconnects = 0
            pending = invoke
            setState(VoiceState.LISTENING)
            begin(invoke, args.lang)
        }
    }

    /** Resolve a waiting listen once with what was heard ("" means stopped or no speech). */
    private fun answer(invoke: Invoke?, text: String, nextState: VoiceState = VoiceState.IDLE) {
        if (invoke == null || pending !== invoke) return
        clearPendingRetry()
        pending = null
        disconnects = 0
        consecutiveErrors = 0
        setState(nextState)
        val out = JSObject()
        out.put("text", text)
        invoke.resolve(out)
    }

    private fun fail(invoke: Invoke, error: Int, detail: String? = null) {
        if (pending !== invoke) return
        clearPendingRetry()
        pending = null
        disconnects = 0
        consecutiveErrors = 0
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

    // One recognizer, reused. Destroying and re-binding it for every sentence makes some
    // phones' recognition service drop the connection: error 11, ERROR_SERVER_DISCONNECTED.
    private fun begin(invoke: Invoke, lang: String) {
        if (pending !== invoke || state != VoiceState.LISTENING || speaking.isNotEmpty()) {
            Log.i(TAG, "begin() aborted (pendingMatch=${pending === invoke}, state=$state, speaking=${speaking.size})")
            return
        }
        val recognitionLanguage = if (lang == "auto" || lang.isBlank()) "ml-IN" else lang
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(activity).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                if (pending !== invoke || recognizer !== r) return
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""
                if (text.isEmpty()) {
                    consecutiveErrors++
                    Log.w(
                        TAG,
                        "Recognizer returned empty result (lang=$recognitionLanguage, consecutiveErrors=$consecutiveErrors/$MAX_CONSECUTIVE_ERRORS)"
                    )
                    if (consecutiveErrors < MAX_CONSECUTIVE_ERRORS) {
                        scheduleRetry(invoke, lang, RETRY_BACKOFF_MS * consecutiveErrors)
                    } else {
                        fail(invoke, SpeechRecognizer.ERROR_NO_MATCH, "No speech recognized after $MAX_CONSECUTIVE_ERRORS attempts. Tap the core to try again.")
                    }
                    return
                }
                Log.i(TAG, "Recognizer onResults (lang=$recognitionLanguage, len=${text.length})")
                answer(invoke, text, nextState = VoiceState.THINKING)
            }
            override fun onError(error: Int) {
                // A dropped recognizer may send more errors after its first: those are not about the new one.
                if (pending !== invoke || recognizer !== r) return
                val name = recognizerErrorName(error)
                when (error) {
                    // Silence, nothing matched, client/busy: back off before retrying and cap consecutive errors.
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        consecutiveErrors++
                        Log.w(
                            TAG,
                            "Recognizer onError $name ($error) lang=$recognitionLanguage consecutiveErrors=$consecutiveErrors/$MAX_CONSECUTIVE_ERRORS"
                        )
                        if (consecutiveErrors < MAX_CONSECUTIVE_ERRORS) {
                            scheduleRetry(invoke, lang, RETRY_BACKOFF_MS * consecutiveErrors)
                        } else {
                            fail(
                                invoke,
                                error,
                                "Microphone paused after $MAX_CONSECUTIVE_ERRORS consecutive recognizer errors ($name). Tap the core to try again."
                            )
                        }
                    }
                    // The recognition service went away (seen on an Honor and a Pixel 11, also while
                    // nobody speaks): start over with a fresh one, a few times, slower each time.
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                        recognizer?.destroy()
                        recognizer = null
                        disconnects++
                        Log.w(
                            TAG,
                            "Recognizer onError $name ($error) lang=$recognitionLanguage disconnects=$disconnects/$MAX_DISCONNECTS"
                        )
                        if (disconnects <= MAX_DISCONNECTS) {
                            scheduleRetry(invoke, lang, RETRY_BACKOFF_MS * disconnects)
                        } else {
                            fail(invoke, error)
                        }
                    }
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                        Log.e(TAG, "Recognizer onError $name ($error) lang=$recognitionLanguage")
                        fail(invoke, error)
                    }
                    else -> {
                        Log.e(TAG, "Recognizer onError $name ($error) lang=$recognitionLanguage")
                        fail(invoke, error)
                    }
                }
            }
            override fun onReadyForSpeech(params: Bundle?) {
                Log.i(TAG, "Recognizer ready (lang=$recognitionLanguage)")
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        Log.i(TAG, "startListening(lang=$recognitionLanguage)")
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, recognitionLanguage)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        })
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
            // Strictly pause wake service and cancel any active recognizer or queued retry before speaking.
            WakeWordService.pause()
            cancelRecognizerInternal(resolvePendingAsEmpty = true)

            val requested = if (args.lang == "auto" || args.lang.isBlank()) null else Locale.forLanguageTag(args.lang)
            if (requested != null && requested.language.equals("en", ignoreCase = true)) {
                englishLocale = requested
            }

            val isMalayalam = isMalayalamText(args.text)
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
            Log.i(TAG, "TTS speak() id=$id isMalayalam=$isMalayalam requestedLang=${args.lang} len=${args.text.length} voice=${t.voice?.name}")
            val speakResult = t.speak(args.text, TextToSpeech.QUEUE_ADD, null, id)
            if (speakResult == TextToSpeech.ERROR) {
                Log.e(TAG, "TTS speak() returned ERROR for utterance $id (isMalayalam=$isMalayalam)")
                speaking.remove(id)?.resolve()
                if (speaking.isEmpty()) setState(VoiceState.IDLE)
            }
        }
    }

    @Command
    fun stop(invoke: Invoke) {
        activity.runOnUiThread {
            cancelRecognizerInternal(resolvePendingAsEmpty = true)
            tts?.stop()
            speaking.values.forEach { it.resolve() }
            speaking.clear()
            setState(VoiceState.IDLE)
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
        clearPendingRetry()
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}

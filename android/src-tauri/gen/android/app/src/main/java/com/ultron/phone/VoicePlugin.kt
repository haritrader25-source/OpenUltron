package com.ultron.phone

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    permissions = [Permission(strings = [Manifest.permission.RECORD_AUDIO], alias = "microphone")]
)
class VoicePlugin(private val activity: Activity) : Plugin(activity) {
    companion object {
        private const val TAG = "VoicePlugin"
        private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
        private val MALAYALAM_LOCALE = Locale("ml", "IN")
    }

    private var recognizer: SpeechRecognizer? = null
    private var pending: Invoke? = null // the listen call still waiting for a sentence
    private var disconnects = 0 // error 11s in a row, without a sentence in between
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var englishLocale: Locale = Locale.US
    private val speaking = ConcurrentHashMap<String, Invoke>()

    override fun load(webView: WebView) {
        tts = TextToSpeech(activity) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            val t = tts
            if (!ttsReady || t == null) {
                Log.e(TAG, "TextToSpeech init failed with status=$status")
            } else {
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String) {}
                    override fun onDone(id: String) { speaking.remove(id)?.resolve() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String) {
                        Log.e(TAG, "TTS utterance error id=$id")
                        speaking.remove(id)?.resolve()
                    }
                    override fun onError(id: String?, errorCode: Int) {
                        Log.e(TAG, "TTS utterance error id=$id errorCode=$errorCode")
                        if (id != null) speaking.remove(id)?.resolve()
                    }
                    override fun onStop(id: String, interrupted: Boolean) { speaking.remove(id)?.resolve() }
                })
                val mlAvailability = t.isLanguageAvailable(MALAYALAM_LOCALE)
                val mlVoice = findMalayalamVoice(t)
                Log.i(
                    TAG,
                    "TTS ready engine=${t.defaultEngine} mlAvailability=$mlAvailability mlVoice=${mlVoice?.name}"
                )
            }
        }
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
                invoke.reject("This phone has no speech recognizer")
                return@runOnUiThread
            }
            if (pending != null) {
                recognizer?.cancel()
                answer(pending, "") // a newer listen replaces it
            }
            pending = invoke
            begin(invoke, args.lang)
        }
    }

    /** Resolve a waiting listen once with what was heard ("" means listen again). */
    private fun answer(invoke: Invoke?, text: String) {
        if (invoke == null || pending !== invoke) return
        pending = null
        disconnects = 0
        val out = JSObject()
        out.put("text", text)
        invoke.resolve(out)
    }

    private fun fail(invoke: Invoke, error: Int) {
        if (pending !== invoke) return
        pending = null
        invoke.reject(if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) "Your phone's speech service isn't answering. Tap the core to try again." else "Speech recognizer error $error")
    }

    // One recognizer, reused. Destroying and re-binding it for every sentence makes some
    // phones' recognition service drop the connection: error 11, ERROR_SERVER_DISCONNECTED.
    private fun begin(invoke: Invoke, lang: String) {
        if (pending !== invoke) return // stopped or replaced while waiting to retry
        val recognitionLanguage = if (lang == "auto" || lang.isBlank()) "ml-IN" else lang
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(activity).also { recognizer = it }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                answer(invoke, results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "")
            }
            override fun onError(error: Int) {
                // A dropped recognizer may send more errors after its first: those are not about the new one.
                if (pending !== invoke || recognizer !== r) return
                when (error) {
                    // silence, nothing matched, or cut off by stop: just listen again
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> answer(invoke, "")
                    // The recognition service went away (seen on an Honor and a Pixel 11, also while
                    // nobody speaks): start over with a fresh one, a few times, slower each time: a new
                    // connection made while the old one still closes is dropped with it.
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                        recognizer?.destroy()
                        recognizer = null
                        if (++disconnects <= 3) {
                            Handler(Looper.getMainLooper()).postDelayed({ begin(invoke, lang) }, 1_000L * disconnects)
                        } else {
                            disconnects = 0
                            fail(invoke, error)
                        }
                    }
                    else -> fail(invoke, error)
                }
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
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
        if (result < TextToSpeech.LANG_AVAILABLE) {
            Log.w(
                TAG,
                "setLanguage(ml-IN) returned $result (engine=${t.defaultEngine}); trying tts.voices lookup"
            )
            val voice = findMalayalamVoice(t)
            if (voice != null) {
                val voiceResult = t.setVoice(voice)
                Log.i(TAG, "setVoice(${voice.name}, locale=${voice.locale}) returned $voiceResult")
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
            invoke.reject("Text-to-speech is not ready")
            return
        }
        if (args.text.isBlank()) {
            invoke.resolve()
            return
        }

        val requested = if (args.lang == "auto" || args.lang.isBlank()) null else Locale.forLanguageTag(args.lang)
        if (requested != null && requested.language.equals("en", ignoreCase = true)) {
            englishLocale = requested
        }

        val hasMalayalam = MALAYALAM_SCRIPT.containsMatchIn(args.text)
        if (hasMalayalam) {
            val applied = applyMalayalamLocale(t)
            if (!applied) {
                Log.w(
                    TAG,
                    "Falling back to $englishLocale because Malayalam TTS is unavailable on engine=${t.defaultEngine}"
                )
                val fallbackResult = t.setLanguage(englishLocale)
                if (fallbackResult < TextToSpeech.LANG_AVAILABLE) {
                    Log.w(TAG, "Fallback setLanguage($englishLocale) returned $fallbackResult")
                }
            }
        } else {
            val target = if (requested != null && !requested.language.equals("ml", ignoreCase = true)) {
                requested
            } else {
                englishLocale
            }
            val result = t.setLanguage(target)
            if (result < TextToSpeech.LANG_AVAILABLE) {
                Log.w(TAG, "setLanguage($target) returned $result; falling back to $englishLocale")
                if (target != englishLocale) {
                    t.setLanguage(englishLocale)
                }
            }
        }

        val id = UUID.randomUUID().toString()
        speaking[id] = invoke
        val speakResult = t.speak(args.text, TextToSpeech.QUEUE_ADD, null, id)
        if (speakResult == TextToSpeech.ERROR) {
            Log.e(TAG, "TTS speak() returned ERROR for utterance $id (hasMalayalam=$hasMalayalam)")
            speaking.remove(id)?.resolve()
        }
    }

    @Command
    fun stop(invoke: Invoke) {
        activity.runOnUiThread {
            recognizer?.cancel()
            answer(pending, "") // the page stops waiting too
        }
        tts?.stop()
        speaking.values.forEach { it.resolve() }
        speaking.clear()
        invoke.resolve()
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
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }
}

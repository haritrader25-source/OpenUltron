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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Smart Reminder foreground service (separate from WakeUpService alarms):
 * - Wakes screen & launches SmartReminderActivity.
 * - Speaks in Malayalam: "ഓർമ്മിപ്പിക്കൽ: <task>".
 * - Listens for voice reply via on-device English recognizer (en-IN -> en-US, no cloud fallback, no Vosk):
 *     - "ok" / "done" / "cheythu" -> mark done, stop.
 *     - "snooze" / "10 minute kazhinju" -> remind again in exactly 10 minutes.
 * - Repeats spoken prompt ONCE after 10 seconds if no response, then closes cleanly.
 */
class SmartReminderService : Service() {
    companion object {
        private const val TAG = "SmartReminderService"
        private const val CHANNEL_ID = "ultron_smart_reminder_channel"
        private const val NOTIFICATION_ID = 8801
        const val ACTION_START = "com.ultron.phone.SMART_REM_START"
        const val ACTION_DONE = "com.ultron.phone.SMART_REM_DONE"
        const val ACTION_SNOOZE = "com.ultron.phone.SMART_REM_SNOOZE"
        const val EXTRA_ID = "id"
        const val EXTRA_TASK = "task"
        const val EXTRA_DAILY = "daily"
        private const val SNOOZE_10M_MS = 10L * 60L * 1000L
        private const val LISTEN_WINDOW_MS = 10_000L
        private const val FINAL_LISTEN_MS = 12_000L

        private val DONE_RE = Regex(
            "\\b(?:ok|okay|okey|o\\s+k|done|cheythu|cheyth|cheyythu|cheydu|finished|finish|stop|got\\s+it|yes|athe|mathi|seri|sheri)\\b|" +
                "ഓക്കേ|ചെയ്തു|കഴിഞ്ഞു|ശരി|മതി|അതെ",
            RegexOption.IGNORE_CASE
        )
        private val SNOOZE_RE = Regex(
            "\\b(?:snooz\\w*|snuz\\w*|snoos\\w*|10\\s*(?:min|mins|minute|minutes)|ten\\s*(?:min|mins|minute|minutes)|pathu\\s*min\\w*|later|pinne)\\b|" +
                "സ്നൂസ്|10\\s*മിനി|പത്ത്\\s*മിനി|പിന്നെ",
            RegexOption.IGNORE_CASE
        )

        @Volatile var active: Boolean = false
        @Volatile var currentTask: String = ""
        @Volatile var statusLabel: String = ""
        @Volatile var lastHeard: String = ""

        fun start(context: Context, id: Int, task: String, daily: Boolean = false): Boolean {
            val intent = Intent(context, SmartReminderService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_TASK, task)
                putExtra(EXTRA_DAILY, daily)
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start SmartReminderService: ${e.message}")
                false
            }
        }

        fun sendDone(context: Context, reason: String = "button_done") {
            if (!active) return
            try {
                context.startService(Intent(context, SmartReminderService::class.java).apply {
                    action = ACTION_DONE
                    putExtra("reason", reason)
                })
            } catch (_: Exception) {}
        }

        fun sendSnooze(context: Context, reason: String = "button_snooze") {
            if (!active) return
            try {
                context.startService(Intent(context, SmartReminderService::class.java).apply {
                    action = ACTION_SNOOZE
                    putExtra("reason", reason)
                })
            } catch (_: Exception) {}
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenLock: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var reminderId = 1
    private var repeatCount = 0
    private var finishing = false
    private var ttsSpeaking = false
    private var wakeWasRunning = false
    private var activeLang = "en-IN"
    private var triedFallback = false
    private var okPartialCount = 0
    private var windowRunnable: Runnable? = null
    private var restartRunnable: Runnable? = null
    private var ttsWatchdog: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DONE -> {
                finishReminder(snooze = false, reason = intent.getStringExtra("reason") ?: "button_done")
                return START_NOT_STICKY
            }
            ACTION_SNOOZE -> {
                finishReminder(snooze = true, reason = intent.getStringExtra("reason") ?: "button_snooze")
                return START_NOT_STICKY
            }
            else -> {
                reminderId = intent?.getIntExtra(EXTRA_ID, 1) ?: 1
                currentTask = intent?.getStringExtra(EXTRA_TASK).orEmpty().ifBlank { "ഓർമ്മിപ്പിക്കൽ" }
                if (active) {
                    launchActivity()
                    return START_NOT_STICKY
                }
                begin()
                return START_NOT_STICKY
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL_ID, "Ultron Smart Reminders", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Voice reminders with Done / Snooze 10m"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(true)
        }
        nm.createNotificationChannel(ch)
    }

    private fun startFg() {
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        val fullPi = PendingIntent.getActivity(this, 8802, Intent(this, SmartReminderActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }, piFlags)
        val donePi = PendingIntent.getService(this, 8803, Intent(this, SmartReminderService::class.java).apply { action = ACTION_DONE }, piFlags)
        val snzPi = PendingIntent.getService(this, 8804, Intent(this, SmartReminderService::class.java).apply { action = ACTION_SNOOZE }, piFlags)
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("ഓർമ്മിപ്പിക്കൽ")
            .setContentText(currentTask)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(fullPi)
            .setFullScreenIntent(fullPi, true)
            .addAction(0, "Done", donePi)
            .addAction(0, "Snooze 10m", snzPi)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (hasMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    try {
                        startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                    } catch (_: SecurityException) {
                        startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                    }
                } else {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                }
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        } catch (_: Exception) {
            try { startForeground(NOTIFICATION_ID, notif) } catch (_: Exception) {}
        }
    }

    private fun launchActivity() {
        try {
            startActivity(Intent(this, SmartReminderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
        } catch (_: Exception) {}
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        try {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron:RemCpu").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
        } catch (_: Exception) {}
        try {
            @Suppress("DEPRECATION")
            screenLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "Ultron:RemScreen"
            ).apply {
                setReferenceCounted(false)
                acquire(40_000L)
            }
        } catch (_: Exception) {}
    }

    private fun begin() {
        active = true
        finishing = false
        repeatCount = 0
        lastHeard = ""
        activeLang = "en-IN"
        triedFallback = false
        okPartialCount = 0
        statusLabel = "ഓർമ്മിപ്പിക്കുന്നു..."
        startFg()
        wakeWasRunning = WakeWordService.running && WakeWordService.enabled
        if (wakeWasRunning) WakeWordService.pause(this)
        acquireLocks()
        launchActivity()
        ReminderDebugLog.append(this, "reminder:smart_start id=$reminderId task=\"$currentTask\"")
        initTts()
    }

    private fun findMlVoice(t: TextToSpeech): Voice? = try {
        t.voices.orEmpty()
            .filter { it.locale.language.equals("ml", true) }
            .sortedWith(compareByDescending<Voice> { it.locale.country.equals("IN", true) }.thenBy { it.isNetworkConnectionRequired })
            .firstOrNull()
    } catch (_: Exception) {
        null
    }

    private fun initTts() {
        try {
            tts = TextToSpeech(applicationContext) { status ->
                handler.post {
                    if (finishing) return@post
                    val t = tts
                    if (status == TextToSpeech.SUCCESS && t != null) {
                        t.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        val r = t.setLanguage(Locale("ml", "IN"))
                        if (r < TextToSpeech.LANG_AVAILABLE || t.voice?.locale?.language?.equals("ml", true) != true) {
                            findMlVoice(t)?.let { t.setVoice(it) }
                        }
                        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) {
                                handler.post {
                                    ttsWatchdog?.let { handler.removeCallbacks(it) }
                                    ttsSpeaking = false
                                    if (utteranceId == "rem_wrap") shutdownAll()
                                    else startListenWindow()
                                }
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                handler.post {
                                    ttsWatchdog?.let { handler.removeCallbacks(it) }
                                    ttsSpeaking = false
                                    if (utteranceId == "rem_wrap") shutdownAll()
                                    else startListenWindow()
                                }
                            }
                            override fun onError(utteranceId: String?, errorCode: Int) {
                                handler.post {
                                    ttsWatchdog?.let { handler.removeCallbacks(it) }
                                    ttsSpeaking = false
                                    if (utteranceId == "rem_wrap") shutdownAll()
                                    else startListenWindow()
                                }
                            }
                        })
                        ttsReady = true
                        speakPrompt()
                    } else {
                        startListenWindow()
                    }
                }
            }
        } catch (_: Exception) {
            startListenWindow()
        }
    }

    private fun speakPrompt() {
        if (finishing || !active) return
        stopRecognizer()
        repeatCount += 1
        val displayLine = "ഓർമ്മിപ്പിക്കൽ: $currentTask"
        val speechLine = ManglishDisplay.toSpeechMalayalam(displayLine)
        statusLabel = if (repeatCount == 1) "പറയുന്നു..." else "വീണ്ടും ഓർമ്മിപ്പിക്കുന്നു..."
        val t = tts
        if (ttsReady && t != null) {
            ttsSpeaking = true
            val res = t.speak(speechLine, TextToSpeech.QUEUE_FLUSH, null, "rem_prompt_$repeatCount")
            if (res == TextToSpeech.ERROR) {
                ttsSpeaking = false
                startListenWindow()
                return
            }
            val wd = Runnable {
                if (!finishing && active) {
                    ttsSpeaking = false
                    startListenWindow()
                }
            }
            ttsWatchdog = wd
            handler.postDelayed(wd, 10_000L)
        } else {
            startListenWindow()
        }
    }

    private fun startListenWindow() {
        if (finishing || !active) return
        statusLabel = "കേൾക്കുന്നു... (Ok / Done / Snooze)"
        startRecognizer()
        windowRunnable?.let { handler.removeCallbacks(it) }
        val waitMs = if (repeatCount < 2) LISTEN_WINDOW_MS else FINAL_LISTEN_MS
        val wr = Runnable {
            windowRunnable = null
            if (finishing || !active) return@Runnable
            if (repeatCount < 2) {
                // Repeat ONCE after 10 seconds if no response.
                speakPrompt()
            } else {
                ReminderDebugLog.append(this, "reminder:no_response id=$reminderId")
                shutdownAll()
            }
        }
        windowRunnable = wr
        handler.postDelayed(wr, waitMs)
    }

    private fun startRecognizer() {
        if (finishing || !active || ttsSpeaking) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val avail = try { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) } catch (_: Exception) { false }
        if (!avail) return
        stopRecognizer()
        val lang = activeLang
        try {
            val rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            recognizer = rec
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    if (finishing || !active || ttsSpeaking) return
                    if ((error == 12 || error == 13) && !triedFallback && activeLang == "en-IN") {
                        triedFallback = true
                        activeLang = "en-US"
                        scheduleRestart(300L)
                    } else if (error != 12 && error != 13 && error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        scheduleRestart(350L)
                    }
                }
                override fun onResults(results: Bundle?) {
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    if (!handleReply(list, isFinal = true) && !finishing && active && !ttsSpeaking) {
                        scheduleRestart(300L)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    if (list.isNotEmpty()) handleReply(list, isFinal = false)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            rec.startListening(intent)
        } catch (_: Exception) {}
    }

    private fun scheduleRestart(delayMs: Long) {
        restartRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            restartRunnable = null
            if (!finishing && active && !ttsSpeaking) startRecognizer()
        }
        restartRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun handleReply(candidates: List<String>, isFinal: Boolean): Boolean {
        if (finishing || !active) return false
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return false
        lastHeard = cleaned.first()
        for (txt in cleaned) {
            val norm = WakeUpService.normalizeCommandText(txt)
            if (SNOOZE_RE.containsMatchIn(norm) || SNOOZE_RE.containsMatchIn(txt)) {
                finishReminder(snooze = true, reason = "voice_snooze:\"$txt\"")
                return true
            }
            if (DONE_RE.containsMatchIn(norm) || DONE_RE.containsMatchIn(txt)) {
                val isBareOk = norm == "ok" || norm == "o k"
                if (isBareOk && !isFinal) {
                    okPartialCount += 1
                    if (okPartialCount < 2) return false
                }
                finishReminder(snooze = false, reason = "voice_done:\"$txt\"")
                return true
            }
        }
        okPartialCount = 0
        return false
    }

    private fun stopRecognizer() {
        restartRunnable?.let { handler.removeCallbacks(it) }
        restartRunnable = null
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    private fun finishReminder(snooze: Boolean, reason: String) {
        if (finishing) return
        finishing = true
        windowRunnable?.let { handler.removeCallbacks(it) }
        ttsWatchdog?.let { handler.removeCallbacks(it) }
        stopRecognizer()

        if (snooze) {
            val atMs = System.currentTimeMillis() + SNOOZE_10M_MS
            val clock = SimpleDateFormat("h:mm a", Locale.US).format(Date(atMs))
            val newId = LocalCommandRouter.scheduleExactReminder(
                this,
                LocalCommandRouter.ParsedReminder(
                    triggerAtMs = atMs,
                    task = currentTask,
                    speechText = "ഓർമ്മിപ്പിക്കൽ: $currentTask",
                    confirmReply = "10 മിനിറ്റ് കഴിഞ്ഞ് ഓർമ്മിപ്പിക്കാം: $currentTask",
                    isRelative = true,
                    mode = LocalCommandRouter.MODE_REMINDER,
                    voiceOnly = true,
                )
            )
            ReminderDebugLog.append(this, "reminder:snoozed_10m id=$newId until=$clock reason=$reason")
            LocalActivityLog.append(this, "reminder_snooze", "id=$newId task=\"$currentTask\" until=$clock reason=$reason")
            handler.post {
                try { Toast.makeText(applicationContext, "10 മിനിറ്റ് കഴിഞ്ഞ് വീണ്ടും ഓർമ്മിപ്പിക്കാം", Toast.LENGTH_LONG).show() } catch (_: Exception) {}
            }
        } else {
            ReminderDebugLog.append(this, "reminder:done id=$reminderId reason=$reason")
            LocalActivityLog.append(this, "reminder_done", "id=$reminderId task=\"$currentTask\" reason=$reason")
            handler.post {
                try { Toast.makeText(applicationContext, "ചെയ്തു എന്ന് മാർക്ക് ചെയ്തു", Toast.LENGTH_SHORT).show() } catch (_: Exception) {}
            }
        }
        shutdownAll()
    }

    private fun shutdownAll() {
        active = false
        windowRunnable?.let { handler.removeCallbacks(it) }
        ttsWatchdog?.let { handler.removeCallbacks(it) }
        stopRecognizer()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (screenLock?.isHeld == true) screenLock?.release() } catch (_: Exception) {}
        wakeLock = null
        screenLock = null
        if (wakeWasRunning) {
            wakeWasRunning = false
            WakeWordService.resume(this)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        shutdownAll()
        super.onDestroy()
    }
}

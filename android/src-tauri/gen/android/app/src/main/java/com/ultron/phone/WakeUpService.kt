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
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Wake-up Talk Mode foreground service:
 * - Bypasses silent / DND using AudioAttributes.USAGE_ALARM (STREAM_ALARM) like a real alarm clock.
 * - Gradually ramps alarm volume from 30% -> 100% and restores original volume on stop.
 * - Launches full-screen WakeUpActivity even when locked / app closed.
 * - Loops varied Malayalam/Manglish TTS lines every 6-8 seconds, mixed with short alarm tone bursts.
 * - Simultaneously listens during gaps with SpeechRecognizer:
 *     - Snooze words ("5 minute koode", "snooze", ...) -> stop now, re-alarm after 5 minutes.
 *     - Stop words ("stop", "mathi", "ezhunettu", "aake", ...) OR ANY real user speech -> awake, stop immediately & greet!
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

        private const val MAX_DURATION_MS = 10L * 60L * 1000L
        private const val SNOOZE_MS = 5L * 60L * 1000L
        private const val GAP_LISTEN_MS = 7_000L
        private const val TONE_BURST_MS = 3_000L

        @Volatile var active: Boolean = false
        @Volatile var currentTask: String = ""
        @Volatile var currentLine: String = ""
        @Volatile var statusLabel: String = "Starting..."
        @Volatile var lastHeard: String = ""
        @Volatile var volumePercent: Int = 30
        @Volatile var elapsedSeconds: Int = 0

        private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
        private val MALAYALAM_LOCALE = Locale("ml", "IN")

        private val SNOOZE_RE = Regex(
            "\\b(?:snooze|snuz|5\\s*(?:min|mins|minute|minutes)|five\\s*min|anju\\s*min|kurach\\w*\\s*k(?:oo|u)d\\w*\\s*(?:urang|sleep|time)?|later|pinne|five\\s*more)\\b|" +
                "സ്നൂസ്|5\\s*മിനി|അഞ്ച്\\s*മിനി|അഞ്ചു\\s*മിനി|കുറച്ചു\\s*കൂടെ|കുറച്ച്\\s*കൂടി",
            RegexOption.IGNORE_CASE
        )

        private val STOP_WORD_RE = Regex(
            "\\b(?:stop|mathi|mathiyayi|ezhunettu|ezhunett|ezhunnellu|aake|wake|awake|ok|okay|nirthu|nirth|shut|off|done|good\\s*morning|yes|athe|aanu)\\b|" +
                "മതി|എഴുന്നേറ്റു|എഴുന്നേറ്റ|നിർത്ത്|നിർത്തൂ|ആകെ|ശരി|ഉണർന്നു|അതെ",
            RegexOption.IGNORE_CASE
        )

        private val WAKE_LINES_ML = listOf(
            "ഹലോ! സമയം ആയി, എഴുന്നേൽക്കൂ! ഞാൻ ഉണർത്താൻ വിളിക്കുകയാണ്.",
            "ഹേയ്, ഇനിയും ഉറങ്ങുകയാണോ? എഴുന്നേറ്റ് മുഖം കഴുകൂ!",
            "നിന്റെ അലാം അടിക്കുകയാണ്, ഒന്ന് പ്രതികരിക്കൂ, എഴുന്നേറ്റോ?",
            "സമയം പോകുന്നുണ്ട് കേട്ടോ, ഉറക്കം മതി, എഴുന്നേൽക്കൂ!",
            "ഹലോ! ഞാൻ സംസാരിക്കുന്നത് കേൾക്കുന്നുണ്ടോ? എന്തെങ്കിലും പറയൂ, അല്ലെങ്കിൽ ഞാൻ തുടരും.",
            "രാവിലെ ആയി, പുതിയ ദിവസം തുടങ്ങാം, എഴുന്നേറ്റ് ഒരു ഗ്ലാസ് വെള്ളം കുടിക്കൂ!",
            "ഇനിയും മറുപടി കിട്ടിയില്ലല്ലോ! നിന്റെ മറുപടി കിട്ടുന്നതുവരെ ഞാൻ നിർത്തില്ല കേട്ടോ.",
            "കണ്ണു തുറക്കൂ, ഒന്ന് എഴുന്നേറ്റ് ഇരിക്കൂ! അഞ്ച് മിനിറ്റ് കൂടി വേണമെങ്കിൽ സ്നൂസ് എന്ന് പറയൂ.",
            "ഹലോ കൂട്ടുകാരാ, ഇനിയുള്ള അഞ്ചു മിനിറ്റ് വളരെ പ്രധാനമാണ്, എഴുന്നേൽക്കൂ!",
            "ഉണർന്നു എന്നറിഞ്ഞാൽ ഉടൻ നിർത്താം. എഴുന്നേറ്റു എന്ന് പറയൂ.",
            "ഇന്ന് ചെയ്യാൻ ഒരുപാട് കാര്യങ്ങൾ ഉണ്ട്, എഴുന്നേൽക്കാൻ നേരമായി!",
            "ഒന്ന് സംസാരിക്കൂ! മതി അല്ലെങ്കിൽ സ്റ്റോപ്പ് എന്ന് പറഞ്ഞാൽ ഞാൻ നിർത്താം.",
        )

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

    private var loopRunnable: Runnable? = null
    private var elapsedRunnable: Runnable? = null
    private var safetyRunnable: Runnable? = null
    private var toneStopRunnable: Runnable? = null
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

    private fun saveAndSetAlarmVolume(pct: Int) {
        val am = audioManager ?: return
        try {
            maxAlarmVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
            if (originalAlarmVol < 0) {
                originalAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val target = ((maxAlarmVol * pct) / 100f).toInt().coerceIn(1, maxAlarmVol)
            am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            volumePercent = ((target * 100f) / maxAlarmVol).toInt()
        } catch (e: Exception) {
            Log.w(TAG, "Could not adjust STREAM_ALARM volume: ${e.message}")
        }
    }

    private fun restoreAlarmVolume() {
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
        startedAtMs = System.currentTimeMillis()
        statusLabel = "Starting wake-up..."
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
        saveAndSetAlarmVolume(30)
        launchFullScreenActivity()
        vibratePulse()

        ReminderDebugLog.append(this, "wakeup:started id=$id task=\"$task\" vol=${volumePercent}%")
        LocalActivityLog.append(this, "wakeup_start", "id=$id task=\"$task\"")

        // Safety timer: max 10 minutes of talking/ringing -> auto-stop & log "no response".
        val safety = Runnable {
            if (!finishing) {
                ReminderDebugLog.append(this, "wakeup:auto_stop id=$alarmId reason=no_response")
                LocalActivityLog.append(this, "wakeup_timeout", "no response after 10 min task=\"$currentTask\"")
                LockedChatHistory.append(this, "wakeup-miss-$alarmId", "ultron", "⏰ Missed wake-up alarm: $currentTask (no response after 10 min)")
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

        // Initialize TTS routed to AudioAttributes.USAGE_ALARM (bypasses silent / DND!).
        initAlarmTts()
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
                                    if (utteranceId == "wakeup_wrap") completeShutdown()
                                    else if (!finishing && active) beginGapListenAndTone()
                                }
                            }
                            override fun onError(utteranceId: String?, errorCode: Int) {
                                mainHandler.post {
                                    clearTtsWatchdog()
                                    if (utteranceId == "wakeup_wrap") completeShutdown()
                                    else if (!finishing && active) beginGapListenAndTone()
                                }
                            }
                        })
                        ttsReady = true
                        applyMalayalamLanguage(t)
                        speakNextLine()
                    } else {
                        Log.w(TAG, "Alarm TTS init failed status=$status; falling back to alarm tone loop")
                        ttsReady = false
                        beginGapListenAndTone()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Alarm TTS exception: ${e.message}")
            beginGapListenAndTone()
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
        stopGapRecognizer()
        stopAlarmTone()

        // Gradually increase alarm volume: 30% -> 45% -> 60% -> 75% -> 90% -> 100%.
        val targetPct = (30 + cycle * 15).coerceAtMost(100)
        saveAndSetAlarmVolume(targetPct)

        val line = buildNextLine()
        currentLine = ManglishDisplay.toDisplayManglish(line)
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
                beginGapListenAndTone()
                return
            }
            clearTtsWatchdog()
            val wd = Runnable {
                if (!finishing && active) beginGapListenAndTone()
            }
            ttsWatchdogRunnable = wd
            mainHandler.postDelayed(wd, 14_000L)
        } else {
            beginGapListenAndTone()
        }
    }

    private fun beginGapListenAndTone() {
        if (finishing || !active) return
        speechHeardThisGap = false
        statusLabel = "Listening for your voice..."

        // Play a short alarm tone burst during the gap (stopped immediately if speech starts).
        playAlarmToneBurst()
        startGapRecognizer()

        clearGapTimers()
        val next = Runnable {
            gapEndRunnable = null
            if (!finishing && active && !speechHeardThisGap) {
                stopAlarmTone()
                stopGapRecognizer()
                speakNextLine()
            }
        }
        gapEndRunnable = next
        mainHandler.postDelayed(next, GAP_LISTEN_MS)
    }

    private fun playAlarmToneBurst() {
        stopAlarmTone()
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
                // Keep alarm tone slightly lower at first, ramping alongside STREAM_ALARM.
                setVolume(0.55f, 0.55f)
                prepare()
                start()
            }
            alarmPlayer = mp
            val stopTone = Runnable {
                toneStopRunnable = null
                stopAlarmTone()
            }
            toneStopRunnable = stopTone
            mainHandler.postDelayed(stopTone, TONE_BURST_MS)
        } catch (e: Exception) {
            Log.w(TAG, "Alarm tone burst failed: ${e.message}")
        }
    }

    private fun stopAlarmTone() {
        toneStopRunnable?.let { mainHandler.removeCallbacks(it) }
        toneStopRunnable = null
        try {
            alarmPlayer?.stop()
            alarmPlayer?.release()
        } catch (_: Exception) {}
        alarmPlayer = null
    }

    private fun startGapRecognizer() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        stopGapRecognizer()
        try {
            val rec = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer = rec
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!finishing && active) statusLabel = "Listening..."
                }
                override fun onBeginningOfSpeech() {
                    if (finishing || !active) return
                    speechHeardThisGap = true
                    stopAlarmTone()
                    statusLabel = "Hearing you..."
                }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    if (!finishing && active && speechHeardThisGap && error != SpeechRecognizer.ERROR_NO_MATCH) {
                        // User tried to speak; treat as awake only if meaningful? Let timeout re-prompt cleanly.
                        speechHeardThisGap = false
                    }
                }
                override fun onResults(results: Bundle?) {
                    handleHeard(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty(), isFinal = true)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    handleHeard(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty(), isFinal = false)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ml-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            }
            rec.startListening(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Gap recognizer error: ${e.message}")
        }
    }

    private fun handleHeard(raw: String, isFinal: Boolean) {
        if (finishing || !active) return
        val text = raw.trim()
        if (text.length < 2) return
        lastHeard = text
        speechHeardThisGap = true
        stopAlarmTone()

        if (SNOOZE_RE.containsMatchIn(text)) {
            finishWakeUp(
                reason = "voice_snooze:\"$text\"",
                spokenWrap = "ശരി, 5 മിനിറ്റ് കഴിഞ്ഞ് വീണ്ടും വിളിക്കാം.",
                snooze = true
            )
            return
        }
        if (STOP_WORD_RE.containsMatchIn(text) || isFinal || text.length >= 4) {
            finishWakeUp(
                reason = "user_speech:\"$text\"",
                spokenWrap = "Good morning! നീ എഴുന്നേറ്റല്ലോ. അലാം നിർത്തി, ഒരു നല്ല ദിവസം ആശംസിക്കുന്നു!",
                snooze = false
            )
        }
    }

    private fun stopGapRecognizer() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    private fun clearGapTimers() {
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
        safetyRunnable?.let { mainHandler.removeCallbacks(it) }
        safetyRunnable = null
        elapsedRunnable?.let { mainHandler.removeCallbacks(it) }
        elapsedRunnable = null
        stopAlarmTone()
        stopGapRecognizer()

        if (snooze) {
            val snoozeAt = System.currentTimeMillis() + SNOOZE_MS
            val clock = SimpleDateFormat("dd MMM, h:mm a", Locale.US).format(Date(snoozeAt))
            val scheduledId = LocalCommandRouter.scheduleExactReminder(
                this,
                LocalCommandRouter.ParsedReminder(
                    triggerAtMs = snoozeAt,
                    task = currentTask.ifBlank { "Wake-up Alarm" },
                    speechText = currentTask.ifBlank { "Wake-up Alarm" },
                    confirmReply = "Snoozed until $clock",
                    isRelative = true,
                    mode = LocalCommandRouter.MODE_WAKEUP
                )
            )
            val log = "wakeup:snooze id=$scheduledId until=$clock reason=$reason"
            ReminderDebugLog.append(this, log)
            LocalActivityLog.append(this, "wakeup_snooze", log)
            LockedChatHistory.append(this, "wakeup-snooze-$alarmId-${System.currentTimeMillis()}", "ultron", "⏰ Snoozed wake-up alarm until $clock")
        } else {
            val log = "wakeup:stopped id=$alarmId reason=$reason elapsed=${elapsedSeconds}s"
            ReminderDebugLog.append(this, log)
            LocalActivityLog.append(this, "wakeup_stop", log)
            if (reason != "no_response") {
                LockedChatHistory.append(this, "wakeup-done-$alarmId-${System.currentTimeMillis()}", "ultron", "⏰ Wake-up alarm stopped ($reason)")
            }
        }

        val t = tts
        if (spokenWrap.isNotBlank() && ttsReady && t != null) {
            statusLabel = if (snooze) "Snoozing 5 min..." else "Good morning!"
            currentLine = ManglishDisplay.toDisplayManglish(spokenWrap)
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
        stopGapRecognizer()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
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
        stopGapRecognizer()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        restoreAlarmVolume()
        releaseLocks()
        active = false
        super.onDestroy()
    }
}

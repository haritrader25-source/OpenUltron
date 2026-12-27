package com.ultron.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Timer finished alert foreground service:
 * - Uses STREAM_ALARM / USAGE_ALARM starting at 50% volume (raises low system alarm vol, restores after stop).
 * - Wakes screen & launches TimerActivity even when locked.
 * - Plays short alarm sound + speaks "ടൈമർ കഴിഞ്ഞു" TWICE in Malayalam.
 */
class TimerService : Service() {
    companion object {
        private const val TAG = "TimerService"
        private const val CHANNEL_ID = "ultron_timer_alarm_channel"
        private const val NOTIFICATION_ID = 8902
        const val ACTION_START = "com.ultron.phone.TIMER_START"
        const val ACTION_STOP = "com.ultron.phone.TIMER_STOP"
        const val EXTRA_LABEL = "label"
        private const val MIN_VOL_PCT = 50
        private const val MALAYALAM_TEXT = "ടൈമർ കഴിഞ്ഞു"

        @Volatile var active: Boolean = false
        @Volatile var currentLabel: String = "Timer"
        @Volatile var statusText: String = "ടൈമർ കഴിഞ്ഞു!"

        fun start(context: Context, label: String): Boolean {
            val intent = Intent(context, TimerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LABEL, label)
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start TimerService: ${e.message}")
                false
            }
        }

        fun sendStop(context: Context) {
            if (!active) return
            try {
                context.startService(Intent(context, TimerService::class.java).apply { action = ACTION_STOP })
            } catch (_: Exception) {}
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var originalAlarmVol = -1
    private var player: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var speakCount = 0
    private var finishing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdownAll()
            return START_NOT_STICKY
        }
        if (active) {
            launchActivity()
            return START_STICKY
        }
        currentLabel = intent?.getStringExtra(EXTRA_LABEL).orEmpty().ifBlank { "Timer" }
        active = true
        finishing = false
        speakCount = 0
        statusText = "ടൈമർ കഴിഞ്ഞു!"
        startFg()
        acquireLocks()
        raiseAlarmVolumeToMin50()
        vibrate()
        launchActivity()
        playChimeThenSpeak()
        // Safety stop after 35s even if TTS hangs.
        handler.postDelayed({ shutdownAll() }, 35_000L)
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL_ID, "Ultron Timer", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Timer finished alarm alert"
            setBypassDnd(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(true)
        }
        nm.createNotificationChannel(ch)
    }

    private fun startFg() {
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        val fullPi = PendingIntent.getActivity(this, 8903, Intent(this, TimerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }, piFlags)
        val stopPi = PendingIntent.getService(this, 8904, Intent(this, TimerService::class.java).apply { action = ACTION_STOP }, piFlags)
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ultron ടൈമർ")
            .setContentText("ടൈമർ കഴിഞ്ഞു!")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(fullPi)
            .setFullScreenIntent(fullPi, true)
            .addAction(0, "Stop", stopPi)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        } catch (_: Exception) {
            try { startForeground(NOTIFICATION_ID, notif) } catch (_: Exception) {}
        }
    }

    private fun launchActivity() {
        try {
            startActivity(Intent(this, TimerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
        } catch (_: Exception) {}
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        try {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron:TimerCpu").apply {
                setReferenceCounted(false)
                acquire(40_000L)
            }
        } catch (_: Exception) {}
        try {
            @Suppress("DEPRECATION")
            screenLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "Ultron:TimerScreen"
            ).apply {
                setReferenceCounted(false)
                acquire(25_000L)
            }
        } catch (_: Exception) {}
    }

    private fun raiseAlarmVolumeToMin50() {
        val am = audioManager ?: return
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_ALARM)
            originalAlarmVol = cur
            val minTarget = Math.ceil((max * MIN_VOL_PCT) / 100.0).toInt().coerceIn(1, max)
            if (cur < minTarget) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, minTarget, 0)
            }
        } catch (_: Exception) {}
    }

    private fun restoreVolume() {
        val am = audioManager ?: return
        if (originalAlarmVol >= 0) {
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, originalAlarmVol, 0) } catch (_: Exception) {}
            originalAlarmVol = -1
        }
    }

    private fun vibrate() {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vib?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400), -1))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(longArrayOf(0, 400, 200, 400), -1)
                }
            }
        } catch (_: Exception) {}
    }

    private fun playChimeThenSpeak() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (uri != null) {
                player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setDataSource(this@TimerService, uri)
                    isLooping = true
                    setVolume(1.0f, 1.0f)
                    prepare()
                    start()
                }
            }
        } catch (_: Exception) {}

        // Play alarm tone for 2.2s, then lower tone & speak "ടൈമർ കഴിഞ്ഞു" TWICE.
        handler.postDelayed({
            if (finishing) return@postDelayed
            try { player?.setVolume(0.15f, 0.15f) } catch (_: Exception) {}
            initTtsAndSpeakTwice()
        }, 2_200L)
    }

    private fun findMlVoice(t: TextToSpeech): Voice? = try {
        t.voices.orEmpty()
            .filter { it.locale.language.equals("ml", true) }
            .sortedWith(compareByDescending<Voice> { it.locale.country.equals("IN", true) }.thenBy { it.isNetworkConnectionRequired })
            .firstOrNull()
    } catch (_: Exception) {
        null
    }

    private fun initTtsAndSpeakTwice() {
        try {
            tts = TextToSpeech(applicationContext) { status ->
                handler.post {
                    if (finishing) return@post
                    val t = tts
                    if (status != TextToSpeech.SUCCESS || t == null) {
                        handler.postDelayed({ shutdownAll() }, 4_000L)
                        return@post
                    }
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
                            handler.post { onSpokenOnce() }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            handler.post { onSpokenOnce() }
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            handler.post { onSpokenOnce() }
                        }
                    })
                    speakNow(t)
                }
            }
        } catch (_: Exception) {
            handler.postDelayed({ shutdownAll() }, 4_000L)
        }
    }

    private fun speakNow(t: TextToSpeech) {
        if (finishing) return
        speakCount += 1
        t.speak(MALAYALAM_TEXT, TextToSpeech.QUEUE_FLUSH, null, "timer_done_$speakCount")
    }

    private fun onSpokenOnce() {
        if (finishing) return
        if (speakCount < 2) {
            handler.postDelayed({
                val t = tts
                if (!finishing && t != null) speakNow(t)
            }, 900L)
        } else {
            handler.postDelayed({ shutdownAll() }, 500L)
        }
    }

    private fun shutdownAll() {
        if (finishing) return
        finishing = true
        active = false
        handler.removeCallbacksAndMessages(null)
        try { player?.stop(); player?.release() } catch (_: Exception) {}
        player = null
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        restoreVolume()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (screenLock?.isHeld == true) screenLock?.release() } catch (_: Exception) {}
        wakeLock = null
        screenLock = null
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

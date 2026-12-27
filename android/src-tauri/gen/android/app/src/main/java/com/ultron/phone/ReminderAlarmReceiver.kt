package com.ultron.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fires voice-first reminders scheduled by LocalCommandRouter via AlarmManager.
 *
 * Lifecycle logs (written to both Logcat and persistent ReminderDebugLog):
 * - reminder:fired id=<id> task=<task>
 * - reminder:dnd_skip_voice id=<id> filter=<f> ringer=<r>
 * - reminder:tts_start id=<id> mode=<service|receiver_temp>
 * - reminder:tts_failed id=<id> reason=<reason>
 */
class ReminderAlarmReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "ReminderAlarmReceiver"
        const val ACTION_TRIGGER = "com.ultron.phone.REMINDER_TRIGGER"
        const val EXTRA_ID = "id"
        const val EXTRA_TASK = "task"
        const val EXTRA_SPEECH = "speech"
        const val EXTRA_MODE = "mode"
        const val EXTRA_DAILY = "daily"
        const val MODE_REMINDER = "reminder"
        const val MODE_WAKEUP = "wakeup"

        private const val SILENT_CHANNEL_ID = "ultron_reminder_silent_channel"
        private const val FALLBACK_SOUND_CHANNEL_ID = "ultron_reminder_fallback_sound_channel"
        private const val TTS_INIT_TIMEOUT_MS = 10_000L
        private const val WAKELOCK_TIMEOUT_MS = 25_000L

        private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
        private val MALAYALAM_LOCALE = Locale("ml", "IN")

        private fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return

            val silent = NotificationChannel(
                SILENT_CHANNEL_ID,
                "Ultron reminders (silent)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Silent backup notification when Ultron speaks a reminder"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(true)
            }
            nm.createNotificationChannel(silent)

            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val fallbackSound = NotificationChannel(
                FALLBACK_SOUND_CHANNEL_ID,
                "Ultron reminders (sound fallback)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Plays a notification sound if reminder voice playback fails"
                setSound(soundUri, audioAttrs)
                enableVibration(true)
                setShowBadge(true)
            }
            nm.createNotificationChannel(fallbackSound)
        }

        private fun openAppIntent(context: Context, id: Int): PendingIntent {
            val open = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            return PendingIntent.getActivity(context, id, open, flags)
        }

        fun postSilentNotification(context: Context, id: Int, task: String, speech: String) {
            ensureChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val n = NotificationCompat.Builder(context, SILENT_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Ultron റിമൈൻഡർ")
                .setContentText(speech.ifBlank { task })
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSilent(true)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(context, id))
                .build()
            nm.notify(5000 + (id and 0x0FFF), n)
        }

        fun postFallbackSoundNotification(context: Context, id: Int, task: String, speech: String, reason: String) {
            ReminderDebugLog.append(context, "reminder:tts_failed id=$id reason=$reason")
            ensureChannels(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val n = NotificationCompat.Builder(context, FALLBACK_SOUND_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Ultron റിമൈൻഡർ")
                .setContentText(speech.ifBlank { task })
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setSound(soundUri)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(context, id))
                .build()
            nm.notify(5000 + (id and 0x0FFF), n)
        }

        fun isDndOrSilent(context: Context): Pair<Boolean, String> {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val filter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm != null) {
                nm.currentInterruptionFilter
            } else {
                NotificationManager.INTERRUPTION_FILTER_ALL
            }
            val ringer = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
            val dndOn = filter != NotificationManager.INTERRUPTION_FILTER_ALL
            val silentOn = ringer != AudioManager.RINGER_MODE_NORMAL
            val detail = "filter=$filter ringer=$ringer"
            return (dndOn || silentOn) to detail
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TRIGGER) return
        val id = intent.getIntExtra(EXTRA_ID, 1)
        val task = intent.getStringExtra(EXTRA_TASK).orEmpty().ifBlank { "റിമൈൻഡർ" }
        val speech = intent.getStringExtra(EXTRA_SPEECH).orEmpty().ifBlank { "$task സമയം ആയി." }
        val mode = intent.getStringExtra(EXTRA_MODE).orEmpty().ifBlank { MODE_REMINDER }
        val daily = intent.getBooleanExtra(EXTRA_DAILY, false)

        // Countdown timer finished: bypasses silent/DND at >=50% STREAM_ALARM and speaks "ടൈമർ കഴിഞ്ഞു" twice.
        if (mode == TimerStore.MODE_TIMER) {
            ReminderDebugLog.append(context, "timer:fired id=$id")
            LocalActivityLog.append(context, "timer_fired", "id=$id")
            TimerStore.clearOnFire(context)
            val firedTime = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date())
            LockedChatHistory.append(context, id = "timer-$id-${System.currentTimeMillis() / 60_000L}", role = "ultron", text = "⏱ ടൈമർ കഴിഞ്ഞു ($firedTime)")
            TimerService.start(context, task)
            try {
                context.startActivity(Intent(context, TimerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                })
            } catch (_: Exception) {}
            return
        }

        ReminderDebugLog.append(context, if (mode == MODE_WAKEUP) "wakeup:fired id=$id task=$task daily=$daily" else "reminder:fired id=$id task=$task daily=$daily")
        if (daily) {
            LocalCommandRouter.rescheduleDailyNextDay(context, id)
        } else {
            LocalCommandRouter.removeReminder(context, id)
        }

        val firedTime = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date())
        LockedChatHistory.append(
            context,
            id = "rem-$id-${System.currentTimeMillis() / 60_000L}",
            role = "ultron",
            text = if (mode == MODE_WAKEUP) "⏰ വേക്കപ്പ് അലാം: $task ($firedTime)" else "⏰ റിമൈൻഡർ${if (daily) " (ദിവസവും)" else ""}: $task ($firedTime)",
        )

        // Wake-up Talk Mode behaves like a real alarm clock: bypasses silent/DND and launches full-screen UI.
        if (mode == MODE_WAKEUP) {
            WakeUpService.start(context, id, task)
            try {
                context.startActivity(Intent(context, WakeUpActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                })
            } catch (_: Exception) {}
            return
        }

        // Smart reminder: check DND / silent mode FIRST — never bypass it for voice-only reminders.
        val (skipVoice, detail) = isDndOrSilent(context)
        if (skipVoice) {
            ReminderDebugLog.append(context, "reminder:dnd_skip_voice id=$id $detail")
            postSilentNotification(context, id, task, speech)
            return
        }

        // Voice-only Smart Reminder: SmartReminderService posts one small silent notification,
        // speaks "ഓർമ്മിപ്പിക്കൽ: <task>", repeats once after 10s, and listens for voice Done/Snooze 10m.
        // NEVER launches a full-screen Activity, alarm UI, snooze buttons, or alarm sound.
        if (SmartReminderService.start(context, id, task, daily)) {
            Log.i(TAG, "Reminder id=$id handed to voice-only SmartReminderService")
            return
        }

        // Fallback if SmartReminderService could not start.
        postSilentNotification(context, id, task, speech)
        if (WakeWordService.speakReminderFromReceiver(context, id, task, speech)) {
            Log.i(TAG, "Reminder id=$id handed to running WakeWordService TTS")
            return
        }
        if (WakeWordService.startForReminder(context, id, task, speech)) {
            Log.i(TAG, "Reminder id=$id starting WakeWordService foreground service for TTS")
            return
        }
        Log.w(TAG, "Fallback direct temp TTS for reminder id=$id")
        speakWithTempTts(context.applicationContext, id, task, speech)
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

    private fun speakWithTempTts(appCtx: Context, id: Int, task: String, speech: String) {
        val pendingResult = goAsync()
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = try {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ultron:ReminderLock")?.apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (_: Exception) {
            null
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        var ttsRef: TextToSpeech? = null
        var timeoutRunnable: Runnable? = null

        fun cleanup(fallbackReason: String? = null) {
            if (!finished.compareAndSet(false, true)) return
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            if (fallbackReason != null) {
                postFallbackSoundNotification(appCtx, id, task, speech, fallbackReason)
            }
            try { ttsRef?.stop(); ttsRef?.shutdown() } catch (_: Exception) {}
            ttsRef = null
            try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
            try { pendingResult.finish() } catch (_: Exception) {}
        }

        val timeout = Runnable { cleanup("temp_tts_timeout") }
        timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, TTS_INIT_TIMEOUT_MS + 10_000L)

        try {
            ttsRef = TextToSpeech(appCtx) { status ->
                val t = ttsRef
                if (status != TextToSpeech.SUCCESS || t == null) {
                    cleanup("temp_tts_init_$status")
                    return@TextToSpeech
                }
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        ReminderDebugLog.append(appCtx, "reminder:tts_start id=$id mode=receiver_temp")
                    }
                    override fun onDone(utteranceId: String?) {
                        Log.i(TAG, "Reminder id=$id temp TTS onDone")
                        cleanup(null)
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        cleanup("temp_tts_onError")
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        cleanup("temp_tts_onError_$errorCode")
                    }
                })
                val isMl = MALAYALAM_SCRIPT.containsMatchIn(speech) || ManglishDisplay.isMalayalamOrManglish(speech)
                val ttsText = if (isMl) {
                    val r = t.setLanguage(MALAYALAM_LOCALE)
                    if (r < TextToSpeech.LANG_AVAILABLE || t.voice?.locale?.language?.equals("ml", ignoreCase = true) != true) {
                        findMalayalamVoice(t)?.let { v -> t.setVoice(v) }
                    }
                    ManglishDisplay.toSpeechMalayalam(speech)
                } else {
                    t.setLanguage(Locale.US)
                    speech
                }
                val res = t.speak(ttsText, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
                if (res == TextToSpeech.ERROR) {
                    cleanup("temp_tts_speak_error")
                }
            }
        } catch (e: Exception) {
            cleanup("temp_tts_exception_${e.javaClass.simpleName}")
        }
    }
}

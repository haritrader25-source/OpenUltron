package com.ultron.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Reschedules persisted pending reminders after device reboot or app update.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) return
        Log.i("BootReceiver", "Rescheduling pending reminders on $action")
        try {
            LocalCommandRouter.rescheduleAllPending(context)
            TimerStore.rescheduleIfActive(context)
        } catch (e: Exception) {
            Log.e("BootReceiver", "Failed to reschedule reminders/timer", e)
        }
    }
}

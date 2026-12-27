package com.ultron.phone

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen lock-screen UI for Smart Reminders ("Done / ചെയിതു" or "Snooze 10 min").
 */
class SmartReminderActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var taskView: TextView
    private lateinit var statusView: TextView
    private lateinit var heardView: TextView

    private val tick = object : Runnable {
        override fun run() {
            if (!SmartReminderService.active) {
                finish()
                return
            }
            taskView.text = SmartReminderService.currentTask.ifBlank { "ഓർമ്മിപ്പിക്കൽ" }
            statusView.text = SmartReminderService.statusLabel
            val heard = SmartReminderService.lastHeard
            heardView.text = if (heard.isNotBlank()) "Heard: \"$heard\"\nOk / Done / Cheythu  |  Snooze = 10 min"
            else "പറയൂ: Ok / Done / Cheythu  |  Snooze = 10 മിനിറ്റ്"
            uiHandler.postDelayed(this, 400L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableWake()
        setContentView(buildUi())
        uiHandler.post(tick)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        enableWake()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun enableWake() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun pill(fill: Int, stroke: Int = 0, r: Int = 24) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(r).toFloat()
        setColor(fill)
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(52), dp(24), dp(40))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0C262E"), Color.parseColor("#081014"))
            )
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(TextView(this).apply {
            text = "🔔 ഓർമ്മിപ്പിക്കൽ"
            setTextColor(Color.parseColor("#7CE0F4"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = pill(Color.parseColor("#2200BCD4"), Color.parseColor("#667CE0F4"), 99)
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(26), dp(20), dp(26))
            background = pill(Color.parseColor("#18FFFFFF"), Color.parseColor("#337CE0F4"), 22)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(28)
                bottomMargin = dp(24)
            }
        }
        taskView = TextView(this).apply {
            text = SmartReminderService.currentTask.ifBlank { "ഓർമ്മിപ്പിക്കൽ" }
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.25f)
        }
        card.addView(taskView)

        statusView = TextView(this).apply {
            text = SmartReminderService.statusLabel
            setTextColor(Color.parseColor("#AEEBF7"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(8))
        }
        card.addView(statusView)

        heardView = TextView(this).apply {
            text = "പറയൂ: Ok / Done / Cheythu  |  Snooze = 10 മിനിറ്റ്"
            setTextColor(Color.parseColor("#B5C9D0"))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        card.addView(heardView)
        root.addView(card)

        root.addView(Button(this).apply {
            text = "DONE / ചെയ്തു"
            isAllCaps = false
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pill(Color.parseColor("#00897B"), Color.parseColor("#64FFDA"), 99)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)).apply { bottomMargin = dp(12) }
            setOnClickListener {
                SmartReminderService.sendDone(this@SmartReminderActivity, "button_done")
                finish()
            }
        })
        root.addView(Button(this).apply {
            text = "Snooze 10 minutes"
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.parseColor("#E0F7FA"))
            background = pill(Color.parseColor("#28FFFFFF"), Color.parseColor("#55FFFFFF"), 99)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
            setOnClickListener {
                SmartReminderService.sendSnooze(this@SmartReminderActivity, "button_snooze")
                finish()
            }
        })
        return root
    }
}

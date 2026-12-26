package com.ultron.phone

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-screen native wake-up UI launched over the lock screen when a Wake-up Talk Mode
 * alarm fires. No WebView startup lag, works even when the app is closed or locked.
 */
class WakeUpActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var clockView: TextView
    private lateinit var taskView: TextView
    private lateinit var lineView: TextView
    private lateinit var statusView: TextView
    private lateinit var heardView: TextView
    private lateinit var offlineWarnView: TextView
    private val timeFmt = SimpleDateFormat("h:mm", Locale.US)
    private val amPmFmt = SimpleDateFormat("a", Locale.US)

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!WakeUpService.active) {
                finish()
                return
            }
            val now = Date()
            clockView.text = "${timeFmt.format(now)} ${amPmFmt.format(now)}"
            val task = WakeUpService.currentTask
            taskView.text = if (task.isNotBlank()) task else "Wake-up Alarm"
            val spoken = WakeUpService.currentLine
            lineView.text = if (spoken.isNotBlank()) spoken else "എഴുന്നേൽക്കൂ! ഞാൻ വിളിക്കുകയാണ്..."
            val elapsed = WakeUpService.elapsedSeconds
            val mm = elapsed / 60
            val ss = elapsed % 60
            statusView.text = "${WakeUpService.statusLabel}  ·  ${"%02d:%02d".format(mm, ss)} / 10:00  ·  Vol ${WakeUpService.volumePercent}%"

            val offErr = WakeUpService.offlineVoiceError
            if (offErr.isNotBlank()) {
                offlineWarnView.visibility = android.view.View.VISIBLE
                val detail = WakeUpService.offlineVoiceDetail
                offlineWarnView.text = if (detail.isNotBlank()) "$offErr\n($detail)" else offErr
                heardView.text = "താഴെയുള്ള STOP അല്ലെങ്കിൽ Snooze ബട്ടൺ ഉപയോഗിക്കുക."
            } else {
                offlineWarnView.visibility = android.view.View.GONE
                val heard = WakeUpService.lastHeard
                heardView.text = if (heard.isNotBlank()) {
                    "കേട്ടത്: \"$heard\"  ·  \"എഴുന്നേറ്റു\" / \"Stop\" അല്ലെങ്കിൽ \"സ്നൂസ്\" പറയൂ."
                } else {
                    "\"എഴുന്നേറ്റു\" / \"Stop\" (നിർത്താൻ)  ·  \"സ്നൂസ്\" / \"5 മിനിറ്റ്\" (Snooze)"
                }
            }
            uiHandler.postDelayed(this, 450L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLockScreenWake()
        setContentView(buildUi())
        uiHandler.post(tickRunnable)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        enableLockScreenWake()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(tickRunnable)
        super.onDestroy()
    }

    private fun enableLockScreenWake() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            try {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                // Optional best-effort dismiss on insecure locks; never blocks Stop/Snooze buttons.
                if (km?.isKeyguardSecure == false) {
                    km.requestDismissKeyguard(this, null)
                }
            } catch (_: Exception) {}
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun roundedBg(fill: Int, stroke: Int = 0, radiusDp: Int = 24): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(dp(1), stroke)
        }
    }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(52), dp(24), dp(40))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#2A0505"), Color.parseColor("#0B0202"), Color.parseColor("#180404"))
            )
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val badge = TextView(this).apply {
            text = "ULTRON WAKE-UP"
            setTextColor(Color.parseColor("#FF8A70"))
            textSize = 13f
            letterSpacing = 0.24f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = roundedBg(Color.parseColor("#33FF3B30"), Color.parseColor("#88FF5B4D"), 99)
        }
        root.addView(badge)

        clockView = TextView(this).apply {
            text = timeFmt.format(Date()) + " " + amPmFmt.format(Date())
            setTextColor(Color.WHITE)
            textSize = 52f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(0, dp(28), 0, dp(8))
        }
        root.addView(clockView)

        taskView = TextView(this).apply {
            text = WakeUpService.currentTask.ifBlank { "Wake-up Alarm" }
            setTextColor(Color.parseColor("#FFD2C4"))
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(24))
        }
        root.addView(taskView)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(22), dp(20), dp(22))
            background = roundedBg(Color.parseColor("#28FFFFFF"), Color.parseColor("#33FF9A80"), 22)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                bottomMargin = dp(20)
            }
        }

        lineView = TextView(this).apply {
            text = WakeUpService.currentLine.ifBlank { "എഴുന്നേൽക്കൂ! ഞാൻ വിളിക്കുകയാണ്..." }
            setTextColor(Color.parseColor("#FFF4F0"))
            textSize = 22f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
        }
        card.addView(lineView)

        statusView = TextView(this).apply {
            text = "Starting..."
            setTextColor(Color.parseColor("#FFB4A0"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(8))
        }
        card.addView(statusView)

        heardView = TextView(this).apply {
            text = "\"എഴുന്നേറ്റു\" / \"Stop\" (നിർത്താൻ)  ·  \"സ്നൂസ്\" / \"5 മിനിറ്റ്\" (Snooze)"
            setTextColor(Color.parseColor("#CCAFA8"))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        card.addView(heardView)

        offlineWarnView = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#FFE082"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(Color.parseColor("#44FF9800"), Color.parseColor("#99FFB74D"), 14)
            visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }
        card.addView(offlineWarnView)

        root.addView(card)

        val stopBtn = Button(this).apply {
            text = "STOP — I'M AWAKE"
            isAllCaps = false
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#E53935"), Color.parseColor("#FF8A80"), 99)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(62)
            ).apply {
                bottomMargin = dp(12)
            }
            setOnClickListener {
                WakeUpService.sendStop(this@WakeUpActivity, "button_stop")
                finish()
            }
        }
        root.addView(stopBtn)

        val snoozeBtn = Button(this).apply {
            text = "Snooze 5 minutes (5 മിനിറ്റ് കൂടി)"
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.parseColor("#FFE4DC"))
            background = roundedBg(Color.parseColor("#33FFFFFF"), Color.parseColor("#55FFFFFF"), 99)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(52)
            )
            setOnClickListener {
                WakeUpService.sendSnooze(this@WakeUpActivity, "button_snooze")
                finish()
            }
        }
        root.addView(snoozeBtn)

        return root
    }
}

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
 * Full-screen lock-screen UI shown when a countdown timer finishes.
 */
class TimerActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!TimerService.active) {
                finish()
                return
            }
            uiHandler.postDelayed(this, 450L)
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
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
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
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(48), dp(28), dp(48))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#1D1030"), Color.parseColor("#0B0612"))
            )
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(TextView(this).apply {
            text = "⏱ ULTRON TIMER"
            setTextColor(Color.parseColor("#C7B8FF"))
            textSize = 13f
            letterSpacing = 0.22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = pill(Color.parseColor("#336C5CE7"), Color.parseColor("#88A29BFE"), 99)
        })
        root.addView(TextView(this).apply {
            text = "ടൈമർ കഴിഞ്ഞു!"
            setTextColor(Color.WHITE)
            textSize = 36f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(36), 0, dp(16))
        })
        root.addView(TextView(this).apply {
            text = "Timer kazhinju"
            setTextColor(Color.parseColor("#D4CCFF"))
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(42))
        })
        root.addView(Button(this).apply {
            text = "STOP"
            isAllCaps = false
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pill(Color.parseColor("#E53935"), Color.parseColor("#FF8A80"), 99)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(62))
            setOnClickListener {
                TimerService.sendStop(this@TimerActivity)
                finish()
            }
        })
        return root
    }
}

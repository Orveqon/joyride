package inc.`fun`.joyride.skydive

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import inc.`fun`.joyride.CommandActivity
import kotlin.math.roundToInt

/** Floating bottom-right "text command" pill shown only while a session is active. */
internal class TextCommandOverlay(private val ax: SkydiveWindows) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private val main = Handler(Looper.getMainLooper())
    private val density = ax.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(ax).scaledTouchSlop
    private var closed = false
    private var sheetOpen = false
    private var dragged = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private fun dp(v: Int) = (v * density).roundToInt()

    private val pill = TextView(ax).apply {
        text = "텍스트 명령"
        contentDescription = "텍스트로 명령 입력"
        textSize = 13f
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(0xffe6e6e6.toInt())
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        minHeight = dp(48)
        setPadding(dp(16), 0, dp(16), 0)
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(0xe61c1c1e.toInt())
            setStroke(dp(1), 0x66ffffff)
        }
        elevation = dp(6).toFloat()
        filterTouchesWhenObscured = true
        setOnClickListener { openCommandSheet() }
        setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragged = false
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downX = params.x
                    downY = params.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragged && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) dragged = true
                    if (dragged) {
                        val bounds = wm.maximumWindowMetrics.bounds
                        params.x = (downX + dx.toInt()).coerceIn(0, (bounds.width() - v.width).coerceAtLeast(0))
                        params.y = (downY + dy.toInt()).coerceIn(0, (bounds.height() - v.height).coerceAtLeast(0))
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragged) v.performClick()
                    return@setOnTouchListener true
                }
            }
            true
        }
    }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    init {
        positionDefault()
        runCatching { wm.addView(pill, params) }.onFailure { closed = true }
    }

    private fun navBottom(): Int {
        val insets = wm.maximumWindowMetrics.windowInsets
        return insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
    }

    private fun positionDefault() {
        pill.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val bounds = wm.maximumWindowMetrics.bounds
        params.x = (bounds.width() - pill.measuredWidth - dp(16)).coerceAtLeast(0)
        params.y = (bounds.height() - navBottom() - pill.measuredHeight - dp(16)).coerceAtLeast(0)
    }

    fun onConfigurationChanged() {
        if (closed) return
        main.post {
            if (closed) return@post
            positionDefault()
            runCatching { wm.updateViewLayout(pill, params) }
            refreshVisibility()
        }
    }

    fun onSheetClosed() {
        sheetOpen = false
        refreshVisibility()
    }

    /** Hide the pill while the command sheet or any app's soft keyboard is open. */
    fun refreshVisibility() {
        if (closed) return
        val imeOpen = runCatching {
            ax.windows?.any {
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && (it.isActive || it.isFocused)
            } == true
        }.getOrDefault(false)
        pill.visibility = if (sheetOpen || imeOpen) View.INVISIBLE else View.VISIBLE
    }

    private fun openCommandSheet() {
        if (closed) return
        sheetOpen = true
        refreshVisibility()
        runCatching {
            ax.startActivity(Intent(ax, CommandActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            ))
        }.onFailure {
            sheetOpen = false
            refreshVisibility()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        runCatching { wm.removeViewImmediate(pill) }
    }
}

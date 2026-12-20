package inc.`fun`.joyride

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.SkydiveForeground

/** Small bottom sheet that sends one typed command to the active session, then returns to the previous app. */
class CommandActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var send: Button
    private lateinit var error: TextView
    private var submitted = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.attributes = window.attributes.apply { dimAmount = 0.35f }
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val ink = 0xffe6e6e6.toInt()
        val muted = 0xffa1a1a6.toInt()
        val accent = 0xff67b3ff.toInt()
        val surface = 0xff1c1c1e.toInt()
        val border = 0xff3a3a3c.toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            setOnClickListener { finish() }
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(surface)
                setStroke(dp(1), border)
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
            filterTouchesWhenObscured = true
        }

        val heading = TextView(this).apply {
            text = "텍스트로 명령"
            textSize = 16f
            setTextColor(ink)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD, false)
            includeFontPadding = false
            isAccessibilityHeading = true
        }

        input = EditText(this).apply {
            hint = "예: 설정 열어줘"
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            textSize = 16f
            setTextColor(ink)
            setHintTextColor(muted)
            background = null
            includeFontPadding = false
            contentDescription = "명령 입력"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { submit(); true } else false
            }
        }

        send = Button(this).apply {
            text = "보내기"
            contentDescription = "명령 보내기"
            isAllCaps = false
            textSize = 15f
            setTextColor(accent)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD, false)
            background = null
            stateListAnimator = null
            minWidth = dp(64)
            minHeight = dp(48)
            setPadding(dp(12), 0, dp(12), 0)
            filterTouchesWhenObscured = true
            setOnClickListener { submit() }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(0xff262628.toInt())
                setStroke(dp(1), border)
            }
            setPadding(dp(16), 0, dp(4), 0)
            addView(input, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(send, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        }

        error = TextView(this).apply {
            textSize = 13f
            setTextColor(0xffff6b6b.toInt())
            includeFontPadding = false
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        panel.addView(heading, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panel.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        panel.addView(error, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        val panelParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        }
        root.addView(panel, panelParams)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val system = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            v.setPadding(system.left, system.top, system.right, maxOf(system.bottom, ime) + dp(8))
            insets
        }
        setContentView(root)
        root.requestApplyInsets()

        fun updateSend() {
            val enabled = input.text.toString().isNotBlank()
            send.isEnabled = enabled
            send.alpha = if (enabled) 1f else .35f
            if (enabled) error.visibility = View.GONE
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = updateSend()
            override fun afterTextChanged(s: Editable?) {}
        })
        updateSend()
        input.requestFocus()
        input.postDelayed({
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }, 120)
    }

    override fun onDestroy() {
        SkydiveForeground.active?.onCommandSheetClosed()
        super.onDestroy()
    }

    private fun submit() {
        if (submitted) return
        val text = input.text.toString().trim()
        if (text.isEmpty()) {
            error.text = "명령을 입력해 주세요."
            error.visibility = View.VISIBLE
            return
        }
        val session = SkydiveForeground.active
        if (session == null || !session.submitText(text)) {
            error.text = "활성 세션이 없습니다. Joyride에서 다시 시작해 주세요."
            error.visibility = View.VISIBLE
            return
        }
        submitted = true
        input.isEnabled = false
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(input.windowToken, 0)
        finish()
    }
}

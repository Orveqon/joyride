package inc.`fun`.joyride.art

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import inc.`fun`.joyride.R
import inc.`fun`.joyride.provider.ProviderConfig
import inc.`fun`.joyride.provider.ProviderConfigStore

/** Device-only provider configuration. The API key is encrypted by ProviderConfigStore. */
internal class ConfigView(
    context: Context,
    private val existing: ProviderConfig?,
    private val back: () -> Unit,
    private val save: (ProviderConfig) -> String?,
) : LinearLayout(context) {
    private val heading = context.title("Connect Gemini")
    private val detail = context.label(
        "Gemini Live API 키를 입력하세요.\n키는 이 기기의 Android Keystore로 암호화되어 저장됩니다."
    )
    private val keyInput = EditText(context).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        hint = if (existing?.apiKey.isNullOrBlank()) "Gemini API key" else "저장된 키 사용 중 (변경하려면 입력)"
        setSingleLine()
        imeOptions = EditorInfo.IME_ACTION_DONE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Gemini API key"
        setTextColor(0xffe6e6e6.toInt())
        setHintTextColor(0xffa1a1a6.toInt())
        textSize = 16f
        background = GradientDrawable().apply {
            cornerRadius = context.dp(16).toFloat()
            setColor(0xff1c1c1e.toInt())
            setStroke(context.dp(1), 0xff3a3a3c.toInt())
        }
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
    }
    private val modelLabel = context.label("모델", size = 14)
    private val modelSpinner = Spinner(context).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, ProviderConfig.MODELS)
        contentDescription = "Gemini Live model"
        setSelection(ProviderConfig.MODELS.indexOf(existing?.model ?: ProviderConfig.DEFAULT_MODEL)
            .coerceAtLeast(0))
    }
    private val voiceCheck = CheckBox(context).apply {
        text = "음성 응답 재생"
        isChecked = existing?.voiceReply ?: true
        setTextColor(0xffe6e6e6.toInt())
        textSize = 16f
    }
    private val error = context.label("", size = 14, color = 0xffff6b6b.toInt()).apply {
        visibility = GONE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val action = context.pill("Save and continue", primary = true, tap = ::submit)

    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(4))
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { back() }
        }, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(18) })
        addView(heading, MATCH_PARENT, WRAP_CONTENT)
        addView(detail, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(keyInput, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) })
        addView(modelLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) })
        addView(modelSpinner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        addView(voiceCheck, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        addView(error, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        addView(action, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) })
    }

    private fun showError(message: String) {
        error.text = message
        error.visibility = VISIBLE
    }

    private fun submit() {
        val typed = keyInput.text.toString().trim()
        val apiKey = typed.ifEmpty { existing?.apiKey.orEmpty() }
        if (apiKey.isBlank()) return showError("Gemini API 키를 입력해 주세요.")
        val model = ProviderConfig.MODELS.getOrElse(modelSpinner.selectedItemPosition) { ProviderConfig.DEFAULT_MODEL }
        val config = ProviderConfig(
            provider = "gemini",
            model = model,
            apiKey = apiKey,
            voice = existing?.voice ?: "Fola",
            language = existing?.language ?: "ko-KR",
            thinkingLevel = existing?.thinkingLevel ?: ProviderConfigStore.DEFAULT_THINKING_LEVEL,
            voiceReply = voiceCheck.isChecked,
        )
        val failure = save(config)
        if (failure != null) showError(failure)
    }
}

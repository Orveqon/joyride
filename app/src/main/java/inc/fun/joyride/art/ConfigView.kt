package inc.`fun`.joyride.art

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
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

/** Device-only provider configuration. API keys are encrypted by ProviderConfigStore. */
internal class ConfigView(
    context: Context,
    private val existing: ProviderConfig?,
    private val back: () -> Unit,
    private val save: (ProviderConfig) -> String?,
) : LinearLayout(context) {
    private data class Preset(val id: String, val label: String, val defaultModel: String, val modelHint: String, val keyHint: String)

    private val presets = listOf(
        Preset("gemini", "Gemini", ProviderConfig.DEFAULT_MODEL,
            "gemini-live-1, gemini-live-duplex-1, gemini-4-live", "Gemini API key"),
        Preset("qwen", "Qwen (Alibaba Model Studio)", ProviderConfig.QWEN_OMNI_MODEL,
            "qwen3.8-omni-flash-realtime", "DashScope API key"),
        Preset("openrouter", "OpenRouter", "",
            "OpenRouter 모델 slug", "OpenRouter API key"),
    )
    private var presetIndex = presets.indexOfFirst { it.id == (existing?.provider ?: "gemini") }.coerceAtLeast(0)

    private val heading = context.title("Connect provider")
    private val detail = context.label(
        "API 키를 입력하세요.\n키는 이 기기의 Android Keystore로 암호화되어 저장됩니다."
    )
    private val providerLabel = context.label("프로바이더", size = 14)
    private val providerSpinner = Spinner(context).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, presets.map { it.label })
        contentDescription = "Provider"
        setSelection(presetIndex)
    }
    private val modelLabel = context.label("모델", size = 14)
    private val modelInput = EditText(context).apply {
        inputType = InputType.TYPE_CLASS_TEXT
        setSingleLine()
        imeOptions = EditorInfo.IME_ACTION_NEXT
        setText(existing?.model ?: presets[presetIndex].defaultModel)
        hint = presets[presetIndex].modelHint
        setTextColor(0xffe6e6e6.toInt())
        setHintTextColor(0xffa1a1a6.toInt())
        textSize = 16f
        background = inputBackground(context)
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
    }
    private val keyLabel = context.label("API 키", size = 14)
    private val keyInput = EditText(context).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine()
        imeOptions = EditorInfo.IME_ACTION_DONE
        setTextColor(0xffe6e6e6.toInt())
        setHintTextColor(0xffa1a1a6.toInt())
        textSize = 16f
        background = inputBackground(context)
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
    }
    private val visionCheck = CheckBox(context).apply {
        text = "화면 비전 전송 (끄면 UI 트리 텍스트만 전송)"
        isChecked = existing?.vision ?: true
        setTextColor(0xffe6e6e6.toInt())
        textSize = 15f
    }
    private val voiceCheck = CheckBox(context).apply {
        text = "음성 응답 재생"
        isChecked = existing?.voiceReply ?: true
        setTextColor(0xffe6e6e6.toInt())
        textSize = 15f
    }
    private val error = context.label("", size = 14, color = 0xffff6b6b.toInt()).apply {
        visibility = GONE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val action = context.pill("Save and continue", primary = true, tap = ::submit)

    private fun inputBackground(ctx: Context) = GradientDrawable().apply {
        cornerRadius = ctx.dp(16).toFloat()
        setColor(0xff1c1c1e.toInt())
        setStroke(ctx.dp(1), 0xff3a3a3c.toInt())
    }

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
        addView(providerLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) })
        addView(providerSpinner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
        addView(modelLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(modelInput, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        addView(keyLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(keyInput, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
        addView(visionCheck, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(voiceCheck, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
        addView(error, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(action, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(14) })

        updateKeyHint()
        providerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == presetIndex) return
                val previousDefault = presets[presetIndex].defaultModel
                val currentModel = modelInput.text.toString().trim()
                presetIndex = position
                val next = presets[position]
                if (currentModel.isEmpty() || currentModel == previousDefault) modelInput.setText(next.defaultModel)
                modelInput.hint = next.modelHint
                updateKeyHint()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun updateKeyHint() {
        val preset = presets[presetIndex]
        keyInput.hint = if (existing?.provider == preset.id && !existing.apiKey.isNullOrBlank()) {
            "저장된 키 사용 중 (변경하려면 입력)"
        } else preset.keyHint
    }

    private fun showError(message: String) {
        error.text = message
        error.visibility = VISIBLE
    }

    private fun submit() {
        val preset = presets[presetIndex]
        val typedKey = keyInput.text.toString().trim()
        val apiKey = typedKey.ifEmpty { if (existing?.provider == preset.id) existing?.apiKey.orEmpty() else "" }
        if (apiKey.isBlank()) return showError("${preset.label} API 키를 입력해 주세요.")
        val model = modelInput.text.toString().trim()
        if (model.isBlank()) return showError("모델 이름을 입력해 주세요.")
        val config = ProviderConfig(
            provider = preset.id,
            model = model,
            apiKey = apiKey,
            voice = existing?.voice ?: "Fola",
            language = existing?.language ?: "ko-KR",
            thinkingLevel = if (model == ProviderConfig.DUPLEX_MODEL) "low" else ProviderConfigStore.DEFAULT_THINKING_LEVEL,
            voiceReply = voiceCheck.isChecked,
            vision = visionCheck.isChecked,
        )
        val failure = save(config)
        if (failure != null) showError(failure)
    }
}

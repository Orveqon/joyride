package inc.`fun`.joyride.provider

import org.json.JSONObject

enum class TransportKind { WEBRTC, WEBSOCKET, HTTP_TURN }
enum class VisionInput { NONE, RTP_VIDEO, JPEG_FRAME }
enum class ErrorCode { AUTH, QUOTA_429, NETWORK, PROTOCOL, UNSUPPORTED, TIMEOUT }

/** What a provider can carry. The session manager picks media paths from this, never from a provider name. */
data class ProviderCaps(
    val transport: TransportKind,
    val vision: VisionInput,
    val audioIn: Boolean = true,
    val audioOut: Boolean = true,
    val tools: Boolean = true,
    val duplex: Boolean = false,
    val maxFrameBytes: Int = 48_000,
    val maxSessionMs: Long = 600_000L,
)

data class ProviderConfig(
    val provider: String = "gemini",
    val model: String = DEFAULT_MODEL,
    val apiKey: String = "",
    val voice: String = "Fola",
    val language: String = "ko-KR",
    val thinkingLevel: String = "minimal",
    val voiceReply: Boolean = true,
    val vision: Boolean = true,
) {
    val configured get() = provider.isNotBlank() && model.isNotBlank() && apiKey.isNotBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("provider", provider)
        .put("model", model)
        .put("api_key", apiKey)
        .put("voice", voice)
        .put("language", language)
        .put("thinking_level", thinkingLevel)
        .put("voice_reply", voiceReply)
        .put("vision", vision)

    /** Key is never written to logs or toString. */
    override fun toString(): String =
        "ProviderConfig(provider=$provider, model=$model, voice=$voice, language=$language, " +
            "thinkingLevel=$thinkingLevel, voiceReply=$voiceReply, vision=$vision, " +
            "apiKey=${if (apiKey.isBlank()) "missing" else "set"})"

    companion object {
        const val DEFAULT_MODEL = "gemini-live-1"
        const val DUPLEX_MODEL = "gemini-live-duplex-1"
        const val GEMINI_WS_MODEL = "gemini-4-live"
        const val QWEN_OMNI_MODEL = "qwen3.8-omni-flash-realtime"
        val GEMINI_MODELS = listOf(DEFAULT_MODEL, DUPLEX_MODEL, GEMINI_WS_MODEL)
        val MODELS = GEMINI_MODELS
        val PROVIDERS = listOf("gemini", "qwen", "openrouter")

        fun fromJson(json: JSONObject): ProviderConfig = ProviderConfig(
            provider = json.optString("provider", "gemini").ifBlank { "gemini" },
            model = json.optString("model", DEFAULT_MODEL).ifBlank { DEFAULT_MODEL },
            apiKey = json.optString("api_key", ""),
            voice = json.optString("voice", "Fola").ifBlank { "Fola" },
            language = json.optString("language", "ko-KR").ifBlank { "ko-KR" },
            thinkingLevel = json.optString("thinking_level", "minimal").ifBlank { "minimal" },
            voiceReply = json.optBoolean("voice_reply", true),
            vision = json.optBoolean("vision", true),
        )
    }
}

sealed interface NormalizedEvent {
    data class SessionReady(val sessionId: String) : NormalizedEvent
    data class ToolCall(val callId: String, val name: String, val args: JSONObject) : NormalizedEvent
    data class AssistantText(val text: String, val final: Boolean) : NormalizedEvent
    data object UserSpeechStarted : NormalizedEvent
    data class Error(val code: ErrorCode, val message: String, val retryable: Boolean = false) : NormalizedEvent
    data class Closed(val reason: String) : NormalizedEvent
}

interface RealtimeSession : AutoCloseable {
    val caps: ProviderCaps

    fun connect(
        config: ProviderConfig,
        tools: List<JSONObject>,
        systemPrompt: String,
        onEvent: (NormalizedEvent) -> Unit,
    )

    fun sendToolResult(callId: String, name: String, isError: Boolean, result: JSONObject)
    fun sendTextContext(text: String) {}
    /** A user-typed command turn; realtime sessions override when the wire form differs from context injection. */
    fun sendUserText(text: String) { sendTextContext(text) }
    fun interrupt() {}
    fun resize(size: Pair<Int, Int>) {}
    override fun close()
}

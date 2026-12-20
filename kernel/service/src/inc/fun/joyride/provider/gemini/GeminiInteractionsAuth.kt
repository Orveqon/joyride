package inc.`fun`.joyride.provider.gemini

import inc.`fun`.joyride.provider.ErrorCode
import inc.`fun`.joyride.provider.ProviderConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class GeminiHttpException(
    val status: Int,
    val code: ErrorCode,
    message: String,
) : IOException(message)

/** Gemini Live Interactions REST handshake (v1beta): create interaction, mint auth token, exchange SDP. */
internal object GeminiInteractionsAuth {
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_RESPONSE = 256 * 1024

    data class Interaction(val id: String, val authToken: String)

    fun interactionBody(config: ProviderConfig, systemPrompt: String, tools: List<JSONObject>): JSONObject {
        val thinking = if (config.model == ProviderConfig.DUPLEX_MODEL && config.thinkingLevel == "minimal") {
            "low"
        } else config.thinkingLevel
        val generation = JSONObject()
            .put("thinking_level", thinking)
            .put("speech_config", JSONArray().put(JSONObject()
                .put("voice", config.voice)
                .put("language", config.language)))
        return JSONObject()
            .put("model", config.model)
            .put("store", false)
            .put("system_instruction", systemPrompt)
            .put("tools", JSONArray(tools))
            .put("generation_config", generation)
    }

    fun createInteraction(
        config: ProviderConfig,
        systemPrompt: String,
        tools: List<JSONObject>,
    ): Interaction {
        val created = post(
            path = "/interactions",
            apiKey = config.apiKey,
            body = interactionBody(config, systemPrompt, tools),
        )
        val id = created.optString("id")
        if (id.isBlank() || id.length > 256) throw GeminiHttpException(200, ErrorCode.PROTOCOL, "Interaction id missing")
        val minted = post(
            path = "/interactions/${encodePath(id)}/auth_tokens",
            apiKey = config.apiKey,
            body = JSONObject(),
        )
        val token = minted.optString("auth_token")
        if (token.isBlank() || token.length > 512) {
            throw GeminiHttpException(200, ErrorCode.PROTOCOL, "Auth token missing")
        }
        return Interaction(id, token)
    }

    fun exchangeWebRtcOffer(interaction: Interaction, offerSdp: String): String {
        val response = post(
            path = "/interactions/${encodePath(interaction.id)}:webrtc?auth_token=${encodeQuery(interaction.authToken)}",
            apiKey = null,
            body = JSONObject().put("offer_sdp", offerSdp),
        )
        val answer = response.optString("answer_sdp")
        if (answer.isBlank() || !answer.startsWith("v=0")) {
            throw GeminiHttpException(200, ErrorCode.PROTOCOL, "WebRTC answer missing")
        }
        return answer
    }

    private fun encodePath(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
    private fun encodeQuery(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun post(path: String, apiKey: String?, body: JSONObject): JSONObject {
        val request = URL("$BASE$path").openConnection() as HttpURLConnection
        try {
            request.requestMethod = "POST"
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = CONNECT_TIMEOUT_MS
            request.readTimeout = READ_TIMEOUT_MS
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/json")
            request.setRequestProperty("User-Agent", "Joyride-Android-Fork/1")
            if (apiKey != null) request.setRequestProperty("x-goog-api-key", apiKey)
            val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
            request.setFixedLengthStreamingMode(bytes.size)
            request.outputStream.use { it.write(bytes) }
            val status = request.responseCode
            val stream = if (status / 100 == 2) request.inputStream else request.errorStream
            val text = stream?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > MAX_RESPONSE) throw IOException("Response too large")
                    out.write(buffer, 0, n)
                }
                out.toString(StandardCharsets.UTF_8.name())
            }.orEmpty()
            if (status / 100 != 2) {
                val message = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }
                    .getOrNull()?.takeIf { it.isNotBlank() } ?: "HTTP $status"
                val code = when (status) {
                    401, 403 -> ErrorCode.AUTH
                    429 -> ErrorCode.QUOTA_429
                    else -> ErrorCode.PROTOCOL
                }
                throw GeminiHttpException(status, code, message.take(500).ifBlank { "HTTP $status" })
            }
            return JSONObject(text)
        } finally {
            request.disconnect()
        }
    }
}

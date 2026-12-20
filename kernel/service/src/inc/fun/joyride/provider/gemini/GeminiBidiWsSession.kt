package inc.`fun`.joyride.provider.gemini

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.provider.ErrorCode
import inc.`fun`.joyride.provider.NormalizedEvent
import inc.`fun`.joyride.provider.ProviderCaps
import inc.`fun`.joyride.provider.ProviderConfig
import inc.`fun`.joyride.provider.RealtimeSession
import inc.`fun`.joyride.provider.TransportKind
import inc.`fun`.joyride.provider.VisionInput
import inc.`fun`.joyride.provider.transport.JpegFrameCapturer
import inc.`fun`.joyride.provider.transport.PcmAudioIo
import inc.`fun`.joyride.skydive.SkydiveForeground
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** BidiGenerateContent setup/message helpers (pure JSON, unit-testable). */
internal object GeminiBidiProtocol {
    fun setupBody(config: ProviderConfig, systemPrompt: String, tools: List<JSONObject>): JSONObject {
        val declarations = JSONArray()
        for (tool in tools) {
            val parameters = tool.optJSONObject("parameters") ?: JSONObject()
            declarations.put(JSONObject()
                .put("name", tool.optString("name"))
                .put("description", tool.optString("description"))
                .put("parameters", uppercaseSchema(parameters)))
        }
        val generation = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        if (config.voice.isNotBlank()) {
            generation.put("speechConfig", JSONObject().put("voiceConfig",
                JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", config.voice))))
        }
        val model = if (config.model.startsWith("models/")) config.model else "models/${config.model}"
        val setup = JSONObject()
            .put("model", model)
            .put("generationConfig", generation)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", declarations)))
            .put("outputAudioTranscription", JSONObject())
        return JSONObject().put("setup", setup)
    }

    private fun uppercaseSchema(schema: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = schema.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (key) {
                "type" -> out.put("type", schema.optString(key).uppercase())
                "properties" -> {
                    val props = schema.optJSONObject(key)
                    val mapped = JSONObject()
                    if (props != null) {
                        val names = props.keys()
                        while (names.hasNext()) {
                            val name = names.next()
                            props.optJSONObject(name)?.let { mapped.put(name, uppercaseSchema(it)) }
                        }
                    }
                    out.put(key, mapped)
                }
                "items" -> schema.optJSONObject(key)?.let { out.put(key, uppercaseSchema(it)) }
                else -> out.put(key, schema.get(key))
            }
        }
        return out
    }
}

/** gemini-4-live over BidiGenerateContent WebSocket: 16k PCM in/out, 1 FPS JPEG video, toolResponse. */
internal class GeminiBidiWsSession(
    private val owner: SkydiveForeground,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
    initialConfig: ProviderConfig,
) : RealtimeSession {
    override val caps: ProviderCaps = ProviderCaps(
        transport = TransportKind.WEBSOCKET,
        vision = if (initialConfig.vision) VisionInput.JPEG_FRAME else VisionInput.NONE,
        audioIn = true,
        audioOut = true,
        tools = true,
        duplex = false,
    )

    private val main = Handler(Looper.getMainLooper())
    private val audio = PcmAudioIo(owner)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private var webSocket: WebSocket? = null
    private var capturer: JpegFrameCapturer? = null
    @Volatile private var ready = false
    @Volatile private var closed = false
    @Volatile private var failed = false
    @Volatile private var activated = false
    private var eventSink: ((NormalizedEvent) -> Unit)? = null
    private var config: ProviderConfig? = null
    private val turnText = StringBuilder()

    private fun emit(event: NormalizedEvent) {
        if (closed && event !is NormalizedEvent.Closed) return
        eventSink?.invoke(event)
    }

    private fun fail(code: ErrorCode, message: String) {
        if (closed || failed) return
        failed = true
        emit(NormalizedEvent.Error(code, message))
    }

    override fun connect(
        config: ProviderConfig,
        tools: List<JSONObject>,
        systemPrompt: String,
        onEvent: (NormalizedEvent) -> Unit,
    ) {
        this.config = config
        eventSink = onEvent
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" +
            URLEncoder.encode(config.apiKey, StandardCharsets.UTF_8.name())
        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed) return
                webSocket.send(GeminiBidiProtocol.setupBody(config, systemPrompt, tools).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!closed) handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!closed) handleMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed) emit(NormalizedEvent.Closed("Session ended"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!closed) fail(ErrorCode.NETWORK, "Connection failed")
            }
        })
    }

    private fun send(message: JSONObject) {
        if (closed) return
        val ws = webSocket ?: return
        runCatching { ws.send(message.toString()) }
    }

    private fun handleMessage(text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (json.has("setupComplete")) {
            main.post { activate() }
            return
        }
        json.optJSONObject("error")?.let { detail ->
            val code = mapError(detail.optString("status") + " " + detail.optString("message"))
            main.post { fail(code, detail.optString("message").ifBlank { "Gemini error" }) }
            return
        }
        json.optJSONObject("toolCall")?.let { call ->
            val calls = call.optJSONArray("functionCalls") ?: return@let
            for (i in 0 until calls.length()) {
                val item = calls.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val name = item.optString("name")
                if (id.isBlank() || name.isBlank()) continue
                val args = item.opt("args") as? JSONObject ?: JSONObject()
                main.post { emit(NormalizedEvent.ToolCall(id, name, args)) }
            }
        }
        json.optJSONObject("serverContent")?.let { handleServerContent(it) }
        json.optJSONObject("goAway")?.let { main.post { emit(NormalizedEvent.Closed("Connection refresh required")) } }
    }

    private fun handleServerContent(content: JSONObject) {
        if (content.optBoolean("interrupted", false)) {
            audio.interrupt()
            synchronized(turnText) { turnText.setLength(0) }
            emit(NormalizedEvent.UserSpeechStarted)
            return
        }
        content.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { piece ->
            synchronized(turnText) { mergeTranscript(turnText, piece) }
        }
        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                if (inline != null) {
                    val mime = inline.optString("mimeType", inline.optString("mime_type"))
                    val data = inline.optString("data")
                    if (data.isNotEmpty() && mime.startsWith("audio/")) {
                        runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull()?.let(audio::playPcm)
                    }
                }
                part.optString("text").takeIf { it.isNotEmpty() }?.let { piece ->
                    synchronized(turnText) { mergeTranscript(turnText, piece) }
                }
            }
        }
        if (content.optBoolean("turnComplete", false)) {
            val text = synchronized(turnText) {
                val value = turnText.toString().trim()
                turnText.setLength(0)
                value
            }
            if (text.isNotEmpty()) main.post { emit(NormalizedEvent.AssistantText(text, true)) }
        }
    }

    private fun mergeTranscript(target: StringBuilder, piece: String) {
        val current = target.toString()
        if (piece == current) return
        if (current.isNotEmpty() && piece.startsWith(current)) {
            target.setLength(0)
            target.append(piece)
        } else {
            target.append(piece)
        }
    }

    private fun activate() {
        if (closed || activated) return
        activated = true
        val cfg = config ?: return
        val audioOk = audio.start { pcm ->
            if (ready && !closed) sendRealtimeAudio(pcm)
        }
        if (!audioOk) {
            fail(ErrorCode.UNSUPPORTED, "Microphone unavailable")
            return
        }
        if (caps.vision != VisionInput.NONE) {
            val frameCapturer = JpegFrameCapturer(owner, permission, caps.maxFrameBytes,
                onFrame = { jpeg, w, h -> if (ready && !closed) sendVideoFrame(jpeg, w, h) },
                onStopped = { if (!closed) emit(NormalizedEvent.Closed("Screen sharing stopped")) })
            capturer = frameCapturer
            if (!frameCapturer.start(size)) {
                fail(ErrorCode.PROTOCOL, "Screen capture failed")
                return
            }
        }
        ready = true
        owner.connected(true)
        emit(NormalizedEvent.SessionReady(cfg.model))
    }

    private fun sendRealtimeAudio(pcm: ByteArray) {
        val data = Base64.encodeToString(pcm, Base64.NO_WRAP)
        send(JSONObject().put("realtimeInput", JSONObject().put("audio",
            JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", data))))
    }

    private fun sendVideoFrame(jpeg: ByteArray, width: Int, height: Int) {
        if (!ready || closed) return
        val generation = owner.generation
        if (generation < 0) return
        if (!owner.frame(generation, SystemClock.uptimeMillis(), width, height)) return
        val data = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        send(JSONObject().put("realtimeInput", JSONObject().put("video",
            JSONObject().put("mimeType", "image/jpeg").put("data", data))))
    }

    override fun sendToolResult(callId: String, name: String, isError: Boolean, result: JSONObject) {
        if (closed) return
        val response = if (isError) JSONObject().put("error", result.optString("error", "failed")) else result
        send(JSONObject().put("toolResponse", JSONObject().put("functionResponses",
            JSONArray().put(JSONObject().put("id", callId).put("name", name).put("response", response)))))
    }

    override fun sendUserText(text: String) {
        if (closed || !ready || text.isBlank()) return
        send(JSONObject()
            .put("clientContent", JSONObject()
                .put("turns", JSONArray().put(JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", text.take(8000))))))
                .put("turnComplete", true)))
    }

    override fun sendTextContext(text: String) {
        if (closed || text.isBlank() || !ready) return
        send(JSONObject().put("realtimeInput", JSONObject().put("text", text.take(8000))))
    }

    override fun interrupt() = audio.interrupt()

    override fun resize(next: Pair<Int, Int>) {
        if (closed) return
        size = next
        main.post { capturer?.resize(next) }
    }

    override fun close() {
        if (closed) return
        closed = true
        ready = false
        runCatching { capturer?.close() }
        capturer = null
        runCatching { audio.close() }
        runCatching { webSocket?.close(1000, "bye") }
        webSocket = null
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    private fun mapError(raw: String): ErrorCode = when {
        raw.contains("RESOURCE_EXHAUSTED", true) || raw.contains("quota", true) || raw.contains("429") -> ErrorCode.QUOTA_429
        raw.contains("UNAUTHENTICATED", true) || raw.contains("PERMISSION_DENIED", true) ||
            raw.contains("401") || raw.contains("403") || raw.contains("API key", true) -> ErrorCode.AUTH
        else -> ErrorCode.PROTOCOL
    }
}

package inc.`fun`.joyride.provider.openai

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
import java.util.concurrent.atomic.AtomicBoolean

/** Pure request builders for the OpenAI Realtime compatible WebSocket providers (Qwen, OpenRouter). */
internal object OpenAIRealtimeProtocol {
    fun url(config: ProviderConfig): String {
        val base = when (config.provider) {
            "qwen" -> "wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime"
            "openrouter" -> "wss://openrouter.ai/api/alpha/realtime"
            else -> error("Unsupported provider")
        }
        return "$base?model=${URLEncoder.encode(config.model, StandardCharsets.UTF_8.name())}"
    }

    fun sessionUpdate(config: ProviderConfig, systemPrompt: String, tools: List<JSONObject>): JSONObject {
        val session = JSONObject()
            .put("modalities", JSONArray().put("text").put("audio"))
            .put("instructions", systemPrompt)
            .put("turn_detection", JSONObject().put("type", "server_vad"))
        val toolArray = JSONArray()
        if (config.provider == "qwen") {
            session.put("input_audio_format", "pcm").put("output_audio_format", "pcm")
            session.put("enable_search", false)
            if (config.vision) {
                session.put("video", JSONObject().put("input",
                    JSONObject().put("representation_compact", "normal")))
            }
            for (tool in tools) {
                toolArray.put(JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject()
                        .put("name", tool.optString("name"))
                        .put("description", tool.optString("description"))
                        .put("parameters", tool.optJSONObject("parameters") ?: JSONObject())))
            }
        } else {
            session.put("input_audio_format", "pcm16").put("output_audio_format", "pcm16")
            for (tool in tools) {
                toolArray.put(JSONObject()
                    .put("type", "function")
                    .put("name", tool.optString("name"))
                    .put("description", tool.optString("description"))
                    .put("parameters", tool.optJSONObject("parameters") ?: JSONObject()))
            }
        }
        session.put("tools", toolArray)
        return JSONObject().put("type", "session.update").put("session", session)
    }
}

/** Qwen3.8-Omni-Flash-Realtime / OpenRouter Realtime alpha over WebSocket (OpenAI Realtime schema). */
internal class OpenAIRealtimeWsSession(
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
    private var config: ProviderConfig = initialConfig
    private var systemPrompt: String = ""
    private var tools: List<JSONObject> = emptyList()
    private var eventSink: ((NormalizedEvent) -> Unit)? = null
    @Volatile private var ready = false
    @Volatile private var closed = false
    @Volatile private var failed = false
    private val activated = AtomicBoolean(false)
    private val updateSent = AtomicBoolean(false)
    private val handledCalls = mutableSetOf<String>()
    private val assistantText = StringBuilder()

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
        this.systemPrompt = systemPrompt
        this.tools = tools
        eventSink = onEvent
        val request = Request.Builder()
            .url(OpenAIRealtimeProtocol.url(config))
            .header("Authorization", "Bearer ${config.apiKey}")
            .build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed) return
                main.postDelayed({ sendSessionUpdate() }, 500)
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

    private fun sendSessionUpdate() {
        if (closed || !updateSent.compareAndSet(false, true)) return
        val ws = webSocket ?: return
        runCatching {
            ws.send(OpenAIRealtimeProtocol.sessionUpdate(config, systemPrompt, tools).toString())
        }
        main.postDelayed({ main.post { activate() } }, 2_000)
    }

    private fun send(message: JSONObject) {
        if (closed) return
        val ws = webSocket ?: return
        runCatching { ws.send(message.toString()) }
    }

    private fun handleMessage(text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (json.optString("type")) {
            "session.created" -> main.post { sendSessionUpdate() }
            "session.updated" -> main.post { activate() }
            "input_audio_buffer.speech_started" -> {
                audio.interrupt()
                emit(NormalizedEvent.UserSpeechStarted)
            }
            "response.audio.delta", "response.output_audio.delta" -> {
                val data = json.optString("delta")
                if (data.isNotEmpty()) {
                    runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull()?.let(audio::playPcm)
                }
            }
            "response.audio_transcript.delta", "response.output_audio_transcript.delta",
            "response.text.delta", "response.output_text.delta" -> {
                val delta = json.optString("delta")
                if (delta.isNotEmpty()) synchronized(assistantText) { assistantText.append(delta) }
            }
            "response.audio_transcript.done", "response.output_audio_transcript.done",
            "response.text.done", "response.output_text.done" -> {
                val full = json.optString("text")
                if (full.isNotEmpty()) synchronized(assistantText) {
                    assistantText.setLength(0)
                    assistantText.append(full)
                }
            }
            "response.done" -> {
                val full = synchronized(assistantText) {
                    val value = assistantText.toString().trim()
                    assistantText.setLength(0)
                    value
                }
                if (full.isNotEmpty()) main.post { emit(NormalizedEvent.AssistantText(full, true)) }
            }
            "response.function_call_arguments.done" -> {
                dispatchToolCall(
                    json.optString("call_id"),
                    json.optString("name"),
                    json.opt("arguments"),
                )
            }
            "response.output_item.done" -> {
                val item = json.optJSONObject("item")
                if (item != null && item.optString("type") == "function_call") {
                    dispatchToolCall(item.optString("call_id"), item.optString("name"), item.opt("arguments"))
                }
            }
            "error" -> {
                val error = json.optJSONObject("error") ?: json
                val message = error.optString("message").ifBlank { "Provider error" }
                val raw = error.optString("code") + " " + error.optString("type") + " " + message
                val code = when {
                    raw.contains("401", true) || raw.contains("403", true) || raw.contains("auth", true) -> ErrorCode.AUTH
                    raw.contains("429", true) || raw.contains("quota", true) || raw.contains("rate", true) -> ErrorCode.QUOTA_429
                    else -> ErrorCode.PROTOCOL
                }
                main.post { fail(code, message) }
            }
        }
    }

    private fun dispatchToolCall(callId: String, name: String, rawArgs: Any?) {
        if (callId.isBlank() || name.isBlank()) return
        synchronized(handledCalls) { if (!handledCalls.add(callId)) return }
        val args = when (rawArgs) {
            is JSONObject -> rawArgs
            is String -> runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
        main.post { emit(NormalizedEvent.ToolCall(callId, name, args)) }
    }

    private fun activate() {
        if (closed || !activated.compareAndSet(false, true)) return
        ready = true
        val audioOk = audio.start { pcm ->
            if (ready && !closed) send(JSONObject()
                .put("type", "input_audio_buffer.append")
                .put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP)))
        }
        if (!audioOk) {
            ready = false
            fail(ErrorCode.UNSUPPORTED, "Microphone unavailable")
            return
        }
        if (caps.vision != VisionInput.NONE) {
            val frameCapturer = JpegFrameCapturer(owner, permission, caps.maxFrameBytes,
                onFrame = { jpeg, w, h -> if (ready && !closed) sendVideoFrame(jpeg, w, h) },
                onStopped = { if (!closed) emit(NormalizedEvent.Closed("Screen sharing stopped")) })
            capturer = frameCapturer
            if (!frameCapturer.start(size)) {
                ready = false
                fail(ErrorCode.PROTOCOL, "Screen capture failed")
                return
            }
        }
        owner.connected(true)
        emit(NormalizedEvent.SessionReady(config.model))
    }

    private fun sendVideoFrame(jpeg: ByteArray, width: Int, height: Int) {
        if (caps.vision == VisionInput.NONE || !ready || closed) return
        val generation = owner.generation
        if (generation < 0) return
        if (!owner.frame(generation, SystemClock.uptimeMillis(), width, height)) return
        send(JSONObject()
            .put("type", "input_image_buffer.append")
            .put("image", Base64.encodeToString(jpeg, Base64.NO_WRAP)))
    }

    override fun sendToolResult(callId: String, name: String, isError: Boolean, result: JSONObject) {
        if (closed) return
        val output = if (isError) JSONObject().put("error", result.optString("error", "failed")).toString()
        else result.toString()
        send(JSONObject()
            .put("type", "conversation.item.create")
            .put("item", JSONObject()
                .put("type", "function_call_output")
                .put("call_id", callId)
                .put("output", output)))
        send(JSONObject().put("type", "response.create"))
    }

    override fun sendUserText(text: String) {
        if (closed || !ready || text.isBlank()) return
        sendTextContext(text)
        send(JSONObject().put("type", "response.create"))
    }

    override fun sendTextContext(text: String) {
        if (closed || !ready || text.isBlank()) return
        send(JSONObject()
            .put("type", "conversation.item.create")
            .put("item", JSONObject()
                .put("type", "message")
                .put("role", "user")
                .put("content", JSONArray().put(JSONObject()
                    .put("type", "input_text")
                    .put("text", text.take(8000))))))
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
}

package inc.`fun`.joyride.skydive

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import inc.`fun`.joyride.provider.ErrorCode
import inc.`fun`.joyride.provider.NormalizedEvent
import inc.`fun`.joyride.provider.ProviderCaps
import inc.`fun`.joyride.provider.ProviderConfig
import inc.`fun`.joyride.provider.RealtimeSession
import inc.`fun`.joyride.provider.Tools
import inc.`fun`.joyride.provider.TransportKind
import inc.`fun`.joyride.provider.VisionInput
import inc.`fun`.joyride.provider.gemini.GeminiBidiWsSession
import inc.`fun`.joyride.provider.gemini.GeminiLiveWebRtcSession
import inc.`fun`.joyride.provider.openai.OpenAIRealtimeWsSession

/** One live session: owns the provider adapter, serializes tool calls and turns events into UI state. */
internal class SessionManager(
    private val owner: SkydiveForeground,
    private val permission: Intent,
    initialSize: Pair<Int, Int>,
    private val config: ProviderConfig,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val session: RealtimeSession = createSession(initialSize)
    private val executor = ActionExecutor(owner, owner.accessibility)
    private val queue = ArrayDeque<NormalizedEvent.ToolCall>()
    private val uiTreeRunnable = Runnable { sendUiTree() }
    private var busy = false
    private var ready = false
    private var closed = false
    private val vision get() = session.caps.vision != VisionInput.NONE

    private fun createSession(size: Pair<Int, Int>): RealtimeSession = when {
        config.provider == "gemini" &&
            (config.model == ProviderConfig.DEFAULT_MODEL || config.model == ProviderConfig.DUPLEX_MODEL) ->
            GeminiLiveWebRtcSession(owner, permission, size, config)
        config.provider == "gemini" && config.model == ProviderConfig.GEMINI_WS_MODEL ->
            GeminiBidiWsSession(owner, permission, size, config)
        config.provider == "qwen" || config.provider == "openrouter" ->
            OpenAIRealtimeWsSession(owner, permission, size, config)
        else -> UnsupportedSession()
    }

    fun start() {
        val tools = Tools.declarations()
        session.connect(config, tools, Tools.SYSTEM_PROMPT) { event ->
            main.post { if (!closed) handle(event) }
        }
    }

    private fun handle(event: NormalizedEvent) {
        when (event) {
            is NormalizedEvent.SessionReady -> {
                ready = true
                Log.i("Joyride", "Session ready ${event.sessionId.take(12)} (${session.caps.transport})")
                if (!vision) {
                    owner.useScreenCoordinates()
                    sendUiTree()
                }
            }
            is NormalizedEvent.ToolCall -> {
                queue.addLast(event)
                runNext()
            }
            is NormalizedEvent.AssistantText -> if (event.text.isNotBlank()) owner.announce(event.text)
            NormalizedEvent.UserSpeechStarted -> owner.interruptInput()
            is NormalizedEvent.Error -> owner.end(errorMessage(event))
            is NormalizedEvent.Closed -> owner.end(event.reason.takeIf { it.isNotBlank() })
        }
    }

    private fun errorMessage(event: NormalizedEvent.Error): String = when (event.code) {
        ErrorCode.AUTH -> "Gemini authentication failed. Check the API key in settings."
        ErrorCode.QUOTA_429 -> "Provider quota exceeded. Try again later."
        ErrorCode.NETWORK -> "Connection lost"
        ErrorCode.TIMEOUT -> "Connection timed out"
        ErrorCode.UNSUPPORTED -> event.message.ifBlank { "Unsupported provider" }
        ErrorCode.PROTOCOL -> event.message.ifBlank { "Session error" }
    }

    private fun runNext() {
        if (closed || busy) return
        val call = queue.removeFirstOrNull() ?: return
        busy = true
        if (!vision) owner.useScreenCoordinates()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        executor.execute(call.name, call.args) { ok, result ->
            if (closed) return@execute
            Log.i("Joyride", "Tool ${call.name} ok=$ok in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
            // Non-vision providers get the updated accessibility tree before the tool result triggers a response.
            if (!vision) {
                owner.useScreenCoordinates()
                sendUiTree()
            }
            session.sendToolResult(call.callId, call.name, !ok, result)
            busy = false
            runNext()
        }
    }

    private fun uiTreeText(): String? = UiTreeExtractor.dump(owner.accessibility, 60)?.let {
        "Current screen UI tree (bounds x1,y1,x2,y2 normalized 0..1000):\n$it"
    }

    private fun sendUiTree() {
        if (closed || !ready || vision) return
        val text = uiTreeText() ?: return
        session.sendTextContext(text)
    }

    /** Called when the focused window changed; useful for vision-less providers. */
    fun onWindowChanged() {
        if (closed || !ready || vision) return
        owner.useScreenCoordinates()
        main.removeCallbacks(uiTreeRunnable)
        main.postDelayed(uiTreeRunnable, 250)
    }

    fun sendTextContext(text: String) = session.sendTextContext(text)
    fun interrupt() = session.interrupt()
    fun resize(size: Pair<Int, Int>) = session.resize(size)

    override fun close() {
        if (closed) return
        closed = true
        queue.clear()
        main.removeCallbacks(uiTreeRunnable)
        session.close()
    }
}

private class UnsupportedSession : RealtimeSession {
    override val caps = ProviderCaps(TransportKind.HTTP_TURN, VisionInput.NONE, false, false, false)
    override fun connect(
        config: ProviderConfig,
        tools: List<org.json.JSONObject>,
        systemPrompt: String,
        onEvent: (NormalizedEvent) -> Unit,
    ) = onEvent(NormalizedEvent.Error(ErrorCode.UNSUPPORTED, "Unsupported provider or model"))
    override fun sendToolResult(callId: String, name: String, isError: Boolean, result: org.json.JSONObject) {}
    override fun close() {}
}

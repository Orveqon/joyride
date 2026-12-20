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
import org.json.JSONObject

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
    private val flushRunnable = Runnable { flushPendingText() }
    private val pendingText = ArrayDeque<String>()
    private var flushAttempts = 0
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
                if (!vision) owner.useScreenCoordinates()
                val startup = SkydiveForeground.takeStartCommand()
                if (!startup.isNullOrBlank()) pendingText.addLast(startup)
                if (pendingText.isNotEmpty()) {
                    flushAttempts = 0
                    scheduleFlush(400)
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
        Log.i("Joyride", "Tool start ${call.name}")
        executor.execute(call.name, call.args) { ok, result ->
            if (closed) return@execute
            Log.i("Joyride", "Tool ${call.name} ok=$ok${if (!ok) " error=${result.optString("error")}" else ""} in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
            val finish: () -> Unit = {
                if (!closed) {
                    val outbound = if (!vision) {
                        owner.useScreenCoordinates()
                        JSONObject(result.toString()).also { enriched ->
                            UiTreeExtractor.dump(owner.accessibility, 60)?.let { enriched.put("ui_tree", it) }
                        }
                    } else result
                    session.sendToolResult(call.callId, call.name, !ok, outbound)
                    busy = false
                    runNext()
                }
            }
            // Give the screen transition a moment before vision-less UI-tree capture / tool result feedback.
            if (!vision) main.postDelayed(finish, 400) else finish()
        }
    }

    private fun uiTreeText(): String? = UiTreeExtractor.dump(owner.accessibility, 60)?.let {
        "Current screen UI tree (bounds x1,y1,x2,y2 normalized 0..1000):\n$it"
    }

    /** Queue a user-typed command and send it once the target app has focus and a fresh frame. */
    fun sendUserText(text: String): Boolean {
        if (closed) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        pendingText.addLast(trimmed)
        flushAttempts = 0
        scheduleFlush(300)
        return true
    }

    private fun scheduleFlush(delayMs: Long) {
        main.removeCallbacks(flushRunnable)
        main.postDelayed(flushRunnable, delayMs)
    }

    private fun flushPendingText() {
        if (closed || pendingText.isEmpty()) return
        if (!ready) { scheduleFlush(200); return }
        if (!vision) owner.useScreenCoordinates()
        if (owner.generation < 0) { scheduleFlush(180); return }
        if (vision && owner.framedGeneration != owner.generation && flushAttempts < 40) {
            flushAttempts++
            scheduleFlush(150)
            return
        }
        flushAttempts = 0
        val text = pendingText.removeFirst()
        val outbound = if (!vision) uiTreeText()?.let { "$it\nUser request: $text" } ?: text else text
        Log.i("Joyride", "Send text turn (${outbound.length} chars)")
        session.sendUserText(outbound)
        if (pendingText.isNotEmpty()) scheduleFlush(350)
    }

    /** Called when the focused window changed; flushes queued text once the target app is back. */
    fun onWindowChanged() {
        if (closed) return
        if (!vision) owner.useScreenCoordinates()
        if (pendingText.isNotEmpty()) {
            flushAttempts = 0
            scheduleFlush(250)
        }
    }

    fun sendTextContext(text: String) = session.sendTextContext(text)
    fun interrupt() = session.interrupt()
    fun resize(size: Pair<Int, Int>) = session.resize(size)

    override fun close() {
        if (closed) return
        closed = true
        queue.clear()
        pendingText.clear()
        main.removeCallbacks(flushRunnable)
        session.close()
    }
}

private class UnsupportedSession : RealtimeSession {
    override val caps = ProviderCaps(TransportKind.HTTP_TURN, VisionInput.NONE, false, false, false)
    override fun connect(
        config: ProviderConfig,
        tools: List<JSONObject>,
        systemPrompt: String,
        onEvent: (NormalizedEvent) -> Unit,
    ) = onEvent(NormalizedEvent.Error(ErrorCode.UNSUPPORTED, "Unsupported provider or model"))
    override fun sendToolResult(callId: String, name: String, isError: Boolean, result: JSONObject) {}
    override fun close() {}
}

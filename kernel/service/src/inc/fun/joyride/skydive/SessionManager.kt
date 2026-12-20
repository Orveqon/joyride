package inc.`fun`.joyride.skydive

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import inc.`fun`.joyride.provider.ErrorCode
import inc.`fun`.joyride.provider.NormalizedEvent
import inc.`fun`.joyride.provider.ProviderConfig
import inc.`fun`.joyride.provider.RealtimeSession
import inc.`fun`.joyride.provider.Tools
import inc.`fun`.joyride.provider.gemini.GeminiLiveWebRtcSession

/** One live session: owns the provider adapter, serializes tool calls and turns events into UI state. */
internal class SessionManager(
    private val owner: SkydiveForeground,
    private val permission: Intent,
    initialSize: Pair<Int, Int>,
    private val config: ProviderConfig,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val session: RealtimeSession = GeminiLiveWebRtcSession(owner, permission, initialSize)
    private val executor = ActionExecutor(owner, owner.accessibility)
    private val queue = ArrayDeque<NormalizedEvent.ToolCall>()
    private var busy = false
    private var closed = false

    fun start() {
        val tools = Tools.declarations()
        session.connect(config, tools, Tools.SYSTEM_PROMPT) { event ->
            main.post { if (!closed) handle(event) }
        }
    }

    private fun handle(event: NormalizedEvent) {
        when (event) {
            is NormalizedEvent.SessionReady -> Log.i("Joyride", "Session ready ${event.sessionId.take(12)}")
            is NormalizedEvent.ToolCall -> {
                queue.addLast(event)
                runNext()
            }
            is NormalizedEvent.AssistantText -> if (event.text.isNotBlank()) owner.announce(event.text)
            NormalizedEvent.UserSpeechStarted -> owner.interruptInput()
            is NormalizedEvent.Error -> owner.end(errorMessage(event.code))
            is NormalizedEvent.Closed -> owner.end(event.reason.takeIf { it.isNotBlank() })
        }
    }

    private fun errorMessage(code: ErrorCode): String = when (code) {
        ErrorCode.AUTH -> "Gemini authentication failed. Check the API key in settings."
        ErrorCode.QUOTA_429 -> "Gemini quota exceeded. Try again later."
        ErrorCode.NETWORK -> "Connection lost"
        ErrorCode.TIMEOUT -> "Connection timed out"
        ErrorCode.UNSUPPORTED -> "Unsupported session"
        ErrorCode.PROTOCOL -> "Gemini session error"
    }

    private fun runNext() {
        if (closed || busy) return
        val call = queue.removeFirstOrNull() ?: return
        busy = true
        executor.execute(call.name, call.args) { ok, result ->
            if (closed) return@execute
            session.sendToolResult(call.callId, call.name, !ok, result)
            busy = false
            runNext()
        }
    }

    fun sendTextContext(text: String) = session.sendTextContext(text)
    fun interrupt() = session.interrupt()
    fun resize(size: Pair<Int, Int>) = session.resize(size)

    override fun close() {
        if (closed) return
        closed = true
        queue.clear()
        session.close()
    }
}

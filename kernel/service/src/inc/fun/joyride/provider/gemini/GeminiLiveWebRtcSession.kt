package inc.`fun`.joyride.provider.gemini

import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.provider.ErrorCode
import inc.`fun`.joyride.provider.NormalizedEvent
import inc.`fun`.joyride.provider.ProviderCaps
import inc.`fun`.joyride.provider.ProviderConfig
import inc.`fun`.joyride.provider.RealtimeSession
import inc.`fun`.joyride.provider.TransportKind
import inc.`fun`.joyride.provider.VisionInput
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveVideo
import kotlinx.coroutines.*
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.PeerConnection.*
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.RtpTransceiver.RtpTransceiverDirection.*
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal open class GeminiPeerEvents : Observer {
    val gathered = CompletableDeferred<Unit>()
    override fun onIceGatheringChange(state: IceGatheringState) {
        if (state == IceGatheringState.COMPLETE) gathered.complete(Unit)
    }
    override fun onIceConnectionChange(state: IceConnectionState) {}
    override fun onIceConnectionReceivingChange(value: Boolean) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
    override fun onSignalingChange(state: SignalingState) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(channel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
}

internal class GeminiSdpDescription : SdpObserver {
    private val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(message: String) { result.completeExceptionally(IllegalStateException(message)) }
    override fun onSetFailure(message: String) = onCreateFailure(message)
    suspend fun await() = withTimeout(10_000) { result.await() }
}

/**
 * Gemini Live Interactions over WebRTC (v1beta): native RTP video/audio plus the "events" DataChannel.
 * The rest of the app talks only NormalizedEvent; no Gemini wire type leaves this class.
 */
internal class GeminiLiveWebRtcSession(
    private val owner: SkydiveForeground,
    private val permission: Intent,
    private var size: Pair<Int, Int>,
    initialConfig: ProviderConfig,
) : RealtimeSession {
    private val vision = initialConfig.vision
    override val caps = ProviderCaps(
        transport = TransportKind.WEBRTC,
        vision = if (vision) VisionInput.RTP_VIDEO else VisionInput.NONE,
        audioIn = true,
        audioOut = true,
        tools = true,
        duplex = false,
    )

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Joyride-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoSource? = null
    private var track: VideoTrack? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var texture: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    private var audioDevice: JavaAudioDeviceModule? = null
    private var audioManager: AudioManager? = null
    private var originalAudioMode: Int = AudioManager.MODE_NORMAL
    private var originalSpeakerphone: Boolean = false
    @Volatile private var channel: DataChannel? = null
    @Volatile private var receiveChannel: DataChannel? = null
    @Volatile private var dataChannelReady = false
    private val pendingSends = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
    private val attachedChannels = java.util.Collections.synchronizedList(mutableListOf<DataChannel>())
    @Volatile private var closed = false
    @Volatile private var live = false
    private val activated = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    @Volatile private var lastForwardedAt = 0L
    private var eventSink: ((NormalizedEvent) -> Unit)? = null
    private var interactionId: String? = null
    private var voiceReply = true
    private val transcripts = mutableMapOf<String, Pair<String, StringBuilder>>()

    private fun emit(event: NormalizedEvent) {
        if (closed && event !is NormalizedEvent.Closed) return
        eventSink?.invoke(event)
    }

    private fun fail(code: ErrorCode, message: String, retryable: Boolean = false) {
        if (closed || !failed.compareAndSet(false, true)) return
        emit(NormalizedEvent.Error(code, message, retryable))
    }

    private val events = object : GeminiPeerEvents() {
        override fun onConnectionChange(state: PeerConnectionState) {
            when (state) {
                PeerConnectionState.CONNECTED -> activateOnce()
                PeerConnectionState.FAILED, PeerConnectionState.DISCONNECTED, PeerConnectionState.CLOSED -> {
                    if (!closed) fail(ErrorCode.NETWORK, "Connection lost")
                }
                else -> Unit
            }
        }

        override fun onDataChannel(channel: DataChannel) {
            // The SDK may open its own "events" channel over DCEP instead of using the client-created one.
            val label = runCatching { channel.label() }.getOrNull()
            if (closed || (label != null && label.isNotEmpty() && label != "events")) {
                runCatching { channel.dispose() }
                return
            }
            attachChannel(channel)
        }
    }

    private fun attachChannel(dc: DataChannel) {
        synchronized(attachedChannels) { if (attachedChannels.contains(dc)) return; attachedChannels.add(dc) }
        if (channel == null || channel?.state() != DataChannel.State.OPEN) channel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {
                when (dc.state()) {
                    DataChannel.State.OPEN -> {
                        if (channel == null || channel?.state() != DataChannel.State.OPEN) channel = dc
                        activateOnce()
                    }
                    DataChannel.State.CLOSED -> {
                        val anyOpen = synchronized(attachedChannels) { attachedChannels.any { it.state() == DataChannel.State.OPEN } }
                        if (!closed && !anyOpen) fail(ErrorCode.NETWORK, "Connection closed")
                    }
                    else -> Unit
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (closed) return
                val size = buffer.data.remaining()
                if (size <= 0 || size > 262_144) return fail(ErrorCode.PROTOCOL, "Invalid message")
                receiveChannel = dc
                channel = dc
                // Some transports deliver JSON events as binary frames; decode them the same way.
                val text = Charsets.UTF_8.decode(buffer.data).toString()
                main.post { if (!closed) handleServerEvent(text) }
            }
        })
    }

    override fun connect(
        config: ProviderConfig,
        tools: List<JSONObject>,
        systemPrompt: String,
        onEvent: (NormalizedEvent) -> Unit,
    ) {
        eventSink = onEvent
        voiceReply = config.voiceReply
        scope.launch {
            var stage = "WebRTC setup"
            try {
                val offerSdp = setupWebRtc(config)
                if (closed) return@launch
                stage = "Gemini signaling"
                val interaction = withContext(Dispatchers.IO) {
                    val created = GeminiInteractionsAuth.createInteraction(config, systemPrompt, tools)
                    val answer = GeminiInteractionsAuth.exchangeWebRtcOffer(created, offerSdp)
                    created to answer
                }
                if (closed) return@launch
                interactionId = interaction.first.id
                stage = "WebRTC answer"
                GeminiSdpDescription().also {
                    pc?.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, interaction.second))
                }.await()
                if (closed) return@launch
                activateOnce()
            } catch (e: GeminiHttpException) {
                Log.w("Joyride", "Gemini HTTP ${e.status}: ${e.message}")
                fail(e.code, e.message ?: "Gemini HTTP ${e.status}")
            } catch (e: IOException) {
                Log.w("Joyride", "$stage failed: ${e.javaClass.simpleName}")
                fail(ErrorCode.NETWORK, "Could not reach Gemini")
            } catch (e: Exception) {
                Log.w("Joyride", "$stage failed: ${e.javaClass.simpleName}${e.message?.let { " ($it)" } ?: ""}")
                fail(ErrorCode.PROTOCOL, e.message?.takeIf { it.isNotBlank() } ?: "$stage failed")
            }
        }
    }

    private suspend fun setupWebRtc(config: ProviderConfig): String {
        initialize(owner)
        val eglBase = EglBase.create().also { egl = it }
        val context = eglBase.eglBaseContext
        val encoderFactory: VideoEncoderFactory? = if (vision) {
            val h264 = SkydiveVideo(context, { owner.generation }, { _, _, _, _ -> },
                { fail(ErrorCode.PROTOCOL, "Video encoding failed") }, injectStime = false)
            if (h264.supportedCodecs.isNotEmpty()) {
                h264
            } else {
                // Emulators and rare devices without a hardware H.264 encoder use WebRTC's software/default encoder.
                Log.w("Joyride", "No hardware H.264 encoder; using default WebRTC encoder")
                DefaultVideoEncoderFactory(context, true, true).also {
                    check(it.supportedCodecs.isNotEmpty()) { "No video encoder" }
                }
            }
        } else null
        val module = JavaAudioDeviceModule.builder(owner.applicationContext).createAudioDeviceModule()
        audioDevice = module
        val builder = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(HardwareVideoDecoderFactory(context))
            .setAudioDeviceModule(module)
        if (encoderFactory != null) builder.setVideoEncoderFactory(encoderFactory)
        val f = builder.createPeerConnectionFactory()
        factory = f
        val peer = checkNotNull(f.createPeerConnection(RTCConfiguration(emptyList()).apply {
            sdpSemantics = SdpSemantics.UNIFIED_PLAN
            bundlePolicy = BundlePolicy.MAXBUNDLE
        }, events)).also { pc = it }
        peer.setAudioPlayout(voiceReply)
        peer.setAudioRecording(false)

        val audioSource = f.createAudioSource(MediaConstraints()).also { audio = it }
        mic = f.createAudioTrack("mic", audioSource).apply { setEnabled(false) }
        peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(SEND_RECV))

        if (vision) {
            val videoSource = f.createVideoSource(true).also { video = it }
            videoSource.adaptOutputFormat(size.first, size.second, CAPTURE_FPS)
            val videoTrack = f.createVideoTrack("screen", videoSource).also { track = it }
            val sender = peer.addTransceiver(videoTrack, RtpTransceiver.RtpTransceiverInit(SEND_ONLY)).sender
            SkydiveVideo.configure(sender)
        }

        // Standard (DCEP) DataChannel named "events": the Live Interactions API multiplexes all JSON here.
        val dc = peer.createDataChannel("events", DataChannel.Init())
        attachChannel(dc)

        val offer = GeminiSdpDescription().also { peer.createOffer(it, MediaConstraints()) }.await()!!
        GeminiSdpDescription().also { peer.setLocalDescription(it, offer) }.await()
        withTimeout(5_000) { events.gathered.await() }
        val sdp = peer.localDescription.description
        if (vision) check(sdp.contains("m=video")) { "Video m-line missing" }
        check(sdp.contains("application")) { "DataChannel m-line missing" }
        return sdp
    }

    private fun activateOnce() {
        if (closed || !activated.compareAndSet(false, true)) return
        scope.launch {
            try {
                activateCapture()
            } catch (e: Exception) {
                Log.w("Joyride", "Screen capture failed: ${e.javaClass.simpleName}")
                fail(ErrorCode.PROTOCOL, "Screen capture failed")
            }
        }
    }

    private fun activateCapture() {
        if (closed) return
        if (vision) {
            val eglContext = egl?.eglBaseContext ?: error("No EGL context")
            val capturer = ScreenCapturerAndroid(permission, object : android.media.projection.MediaProjection.Callback() {
                override fun onStop() {
                    if (!closed) emit(NormalizedEvent.Closed("Screen sharing stopped"))
                }
                override fun onCapturedContentResize(width: Int, height: Int) {
                    main.post { if (!closed) owner.observe() }
                }
            })
            val helper = SurfaceTextureHelper.create("Joyride-screen", eglContext)
            texture = helper
            val sink = video!!.capturerObserver
            capturer.initialize(helper, owner, object : CapturerObserver by sink {
                override fun onFrameCaptured(frame: VideoFrame) {
                    // Never forward frames while the focused window is disallowed, locked or a password field.
                    if (!live || closed) return
                    val generation = owner.generation
                    if (generation < 0) return
                    // VirtualDisplay delivers every vsync; Gemini video input is capped at 1 FPS.
                    val now = SystemClock.elapsedRealtime()
                    if (lastForwardedAt != 0L && now - lastForwardedAt < 950L) return
                    lastForwardedAt = now
                    if (!owner.frame(generation, now, frame.buffer.width, frame.buffer.height)) return
                    sink.onFrameCaptured(frame)
                }
            })
            capture = capturer
            capturer.startCapture(size.first, size.second, CAPTURE_FPS)
        }
        live = true
        if (voiceReply) {
            runCatching {
                val manager = owner.getSystemService(AudioManager::class.java)
                if (manager != null) {
                    audioManager = manager
                    originalAudioMode = manager.mode
                    originalSpeakerphone = manager.isSpeakerphoneOn
                    manager.mode = AudioManager.MODE_IN_COMMUNICATION
                    manager.isSpeakerphoneOn = true
                }
            }
        }
        pc?.setAudioPlayout(voiceReply)
        pc?.setAudioRecording(true)
        mic?.setEnabled(true)
        main.post {
            if (!closed) {
                owner.connected(true)
                emit(NormalizedEvent.SessionReady(interactionId.orEmpty()))
            }
        }
    }

    override fun sendToolResult(callId: String, name: String, isError: Boolean, result: JSONObject) {
        if (closed) return
        val body = JSONObject()
            .put("event_type", "function_result")
            .put("call_id", callId)
            .put("name", name)
            .put("is_error", isError)
            .put("result", result)
        send(body)
    }

    override fun sendTextContext(text: String) {
        if (closed || text.isBlank()) return
        send(JSONObject().put("event_type", "input")
            .put("content", org.json.JSONArray().put(JSONObject()
                .put("type", "text").put("text", text.take(8000)))))
    }

    private fun send(body: JSONObject) {
        if (closed) return
        if (!dataChannelReady) {
            synchronized(pendingSends) { if (pendingSends.size < 64) pendingSends.addLast(body) }
            return
        }
        val preferred = receiveChannel ?: channel
        val dc = listOfNotNull(preferred).firstOrNull { it.state() == DataChannel.State.OPEN }
            ?: synchronized(attachedChannels) { attachedChannels.firstOrNull { it.state() == DataChannel.State.OPEN } }
            ?: return
        runCatching {
            val ok = dc.send(DataChannel.Buffer(ByteBuffer.wrap(body.toString().toByteArray(Charsets.UTF_8)), false))
            if (!ok) Log.w("Joyride", "DataChannel send failed")
        }.onFailure { Log.w("Joyride", "DataChannel send failed: ${it.javaClass.simpleName}") }
    }

    private fun flushPendingSends() {
        val queued = synchronized(pendingSends) { pendingSends.toList().also { pendingSends.clear() } }
        for (body in queued) send(body)
    }

    private fun handleServerEvent(text: String) {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return
        // Live Interactions may batch server events in {"events":[...]} frames.
        val batch = root.optJSONArray("events")
        if (batch != null) {
            for (i in 0 until batch.length()) batch.optJSONObject(i)?.let(::handleServerEventObject)
        } else {
            handleServerEventObject(root)
        }
    }

    private fun handleServerEventObject(json: JSONObject) {
        val eventType = json.optString("event_type")
        if (eventType in LIFECYCLE_EVENTS) Log.i("Joyride", "Gemini event $eventType")
        if (eventType == "interaction.connected" && !dataChannelReady) {
            dataChannelReady = true
            flushPendingSends()
            return
        }
        when (eventType) {
            "function_call" -> {
                val callId = json.optString("call_id")
                val name = json.optString("name")
                if (callId.isBlank() || name.isBlank()) return
                val args = when (val raw = json.opt("arguments")) {
                    is JSONObject -> raw
                    is String -> runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
                    else -> JSONObject()
                }
                Log.i("Joyride", "Gemini function_call $name")
                emit(NormalizedEvent.ToolCall(callId, name, args))
            }
            "output.transcript.start" -> {
                val id = json.optString("transcript_id")
                if (id.isNotBlank()) {
                    synchronized(transcripts) {
                        transcripts[id] = (json.optString("source", "model").ifBlank { "model" }) to StringBuilder()
                    }
                }
            }
            "output.transcript.delta" -> {
                val id = json.optString("transcript_id")
                val delta = json.optString("text")
                if (id.isNotBlank() && delta.isNotEmpty() &&
                    json.optString("transcription_type") != "interim") {
                    synchronized(transcripts) { transcripts[id]?.second?.append(delta) }
                }
            }
            "output.transcript.stop" -> {
                val id = json.optString("transcript_id")
                val entry = synchronized(transcripts) { transcripts.remove(id) }
                if (entry != null && entry.first == "model") {
                    val finalText = entry.second.toString().trim()
                    if (finalText.isNotEmpty()) emit(NormalizedEvent.AssistantText(finalText, true))
                }
            }
            "output.interrupted" -> emit(NormalizedEvent.UserSpeechStarted)
            "interaction.status_update" -> when (json.optString("status")) {
                "failed" -> fail(ErrorCode.PROTOCOL, "Gemini session failed")
                "completed", "cancelled" -> emit(NormalizedEvent.Closed("Session ended"))
            }
            "interaction.completed", "interaction.cancelled", "interaction.canceled" ->
                emit(NormalizedEvent.Closed("Session ended"))
            "interaction.requires_reconnection" -> emit(NormalizedEvent.Closed("Connection refresh required"))
            "error" -> {
                val detail = json.optJSONObject("error") ?: json
                val raw = detail.optString("code") + " " + detail.optString("message")
                val code = when {
                    raw.contains("RESOURCE_EXHAUSTED", true) || raw.contains("429") || raw.contains("quota", true) ->
                        ErrorCode.QUOTA_429
                    raw.contains("UNAUTHENTICATED", true) || raw.contains("PERMISSION_DENIED", true) ||
                        raw.contains("401") || raw.contains("403") -> ErrorCode.AUTH
                    else -> ErrorCode.PROTOCOL
                }
                fail(code, detail.optString("message").ifBlank { "Gemini session error" })
            }
        }
    }

    override fun resize(next: Pair<Int, Int>) {
        if (!vision) return
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            runCatching {
                video?.adaptOutputFormat(next.first, next.second, CAPTURE_FPS)
                capture?.changeCaptureFormat(next.first, next.second, CAPTURE_FPS)
            }.onFailure { fail(ErrorCode.PROTOCOL, "Screen resize failed") }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        live = false
        val dc = listOfNotNull(receiveChannel ?: channel).firstOrNull { it.state() == DataChannel.State.OPEN }
        if (dc != null) {
            runCatching {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(
                    JSONObject().put("event_type", "interaction.complete").toString().toByteArray(Charsets.UTF_8)
                ), false))
            }
        }
        runCatching { capture?.stopCapture() }
        runCatching { restoreAudio() }
        scope.launch {
            runCatching { mic?.setEnabled(false) }
            runCatching { pc?.setAudioRecording(false) }
            runCatching { capture?.dispose() }
            capture = null
            val attached = synchronized(attachedChannels) {
                attachedChannels.toList().also { attachedChannels.clear() }
            }
            attached.forEach { runCatching { it.dispose() } }
            channel = null
            receiveChannel = null
            synchronized(pendingSends) { pendingSends.clear() }
            runCatching { pc?.dispose() }
            pc = null
            runCatching { track?.dispose() }
            track = null
            runCatching { mic?.dispose() }
            mic = null
            runCatching { audio?.dispose() }
            audio = null
            runCatching { video?.dispose() }
            video = null
            runCatching { texture?.dispose() }
            texture = null
            runCatching { factory?.dispose() }
            factory = null
            runCatching { audioDevice?.release() }
            audioDevice = null
            runCatching { egl?.release() }
            egl = null
            worker.close()
        }
    }

    private fun restoreAudio() {
        val manager = audioManager ?: return
        manager.mode = originalAudioMode
        manager.isSpeakerphoneOn = originalSpeakerphone
        audioManager = null
    }

    companion object {
        // Live Interactions video input is at most 1 FPS (both native tracks and DataChannel JPEG).
        const val CAPTURE_FPS = 1
        private val LIFECYCLE_EVENTS = setOf(
            "interaction.connected", "interaction.completed", "interaction.cancelled", "interaction.canceled",
            "interaction.requires_reconnection", "error",
        )

        private var initialized = false
        @Synchronized
        private fun initialize(context: android.content.Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                .builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions())
            initialized = true
        }
    }
}

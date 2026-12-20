package inc.`fun`.joyride.provider.transport

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import kotlin.concurrent.thread

/** 16 kHz mono PCM microphone capture and 24 kHz mono PCM playback for WebSocket providers. */
internal class PcmAudioIo(context: Context) : AutoCloseable {
    companion object {
        const val CAPTURE_RATE = 16_000
        const val PLAYBACK_RATE = 24_000
        private const val CHUNK_BYTES = 3_200 // 100 ms of 16-bit mono at 16 kHz
        private const val TAG = "JoyrideAudio"
    }

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val originalMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
    private val originalSpeaker = audioManager?.isSpeakerphoneOn ?: false
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false
    @Volatile private var closed = false

    fun start(onPcm: (ByteArray) -> Unit): Boolean {
        if (closed) return false
        val minBuffer = AudioRecord.getMinBufferSize(
            CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                CAPTURE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, CHUNK_BYTES * 2),
            )
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord unavailable: ${e.javaClass.simpleName}")
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return false
        }
        val minTrack = AudioTrack.getMinBufferSize(
            PLAYBACK_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val player = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(PLAYBACK_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minTrack, PLAYBACK_RATE * 2 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (player.state != AudioTrack.STATE_INITIALIZED) {
            player.release()
            recorder.release()
            return false
        }
        record = recorder
        track = player
        runCatching {
            audioManager?.let { manager ->
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                manager.isSpeakerphoneOn = true
            }
        }
        player.play()
        recorder.startRecording()
        capturing = true
        captureThread = thread(name = "Joyride-mic", isDaemon = true) {
            val buffer = ByteArray(CHUNK_BYTES)
            try {
                while (capturing && !closed) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) onPcm(buffer.copyOf(read))
                    else if (read < 0) break
                }
            } catch (_: Exception) {
            } finally {
                runCatching { recorder.stop() }
            }
        }
        return true
    }

    fun playPcm(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        val player = track ?: return
        runCatching {
            player.write(pcm, 0, pcm.size)
        }
    }

    /** Flush queued playback after an interruption without rebuilding the track. */
    fun interrupt() {
        val player = track ?: return
        runCatching {
            player.pause()
            player.flush()
            player.play()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        capturing = false
        runCatching { record?.stop() }
        runCatching { captureThread?.join(500) }
        runCatching { record?.release() }
        record = null
        captureThread = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.release() }
        track = null
        runCatching {
            audioManager?.let { manager ->
                manager.mode = originalMode
                manager.isSpeakerphoneOn = originalSpeaker
            }
        }
    }
}

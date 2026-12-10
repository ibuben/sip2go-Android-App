package uz.ex.sip2go.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import uz.ex.sip2go.network.Protocol
import uz.ex.sip2go.recording.CallRecorder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class CallAudioSession(
    private val context: Context,
    private val callId: UUID,
    private val onSendAudio: (ByteArray) -> Unit,
    private val onRouteChanged: (CallAudioRoute) -> Unit = {},
) {
    private val codec = OpusCodec(sampleRate = 8000)
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val held = AtomicBoolean(false)
    private val dtmfTonePlayer = DtmfTonePlayer()
    private val silenceFrame: ShortArray by lazy { ShortArray(codec.frameSamples) }

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var captureThread: Thread? = null
    private var playoutThread: Thread? = null

    // Downlink: frames from the WebSocket go into an adaptive jitter buffer;
    // a dedicated thread paced by AudioTrack takes exactly one frame per
    // 20 ms. Writing straight into AudioTrack from the network thread used to
    // keep every burst after a network stall as permanent delay.
    private val jitterBuffer = AdaptiveJitterBuffer(
        decode = { codec.decode(it) },
        conceal = { codec.conceal() },
        frameSamples = codec.frameSamples,
    )
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var audioRouter: CallAudioRouter? = null
    @Volatile
    private var recorder: CallRecorder? = null

    fun setRecorder(value: CallRecorder?) {
        recorder = value
    }

    fun isRunning(): Boolean = running.get()

    /** @return true if capture/playback started successfully */
    fun start(initialRoute: CallAudioRoute? = null): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val audioManager = context.getSystemService(AudioManager::class.java)
        previousAudioMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioRouter = CallAudioRouter(context, onRouteChanged).also { it.start(initialRoute) }
        dtmfTonePlayer.start()

        val sampleRate = codec.sampleRate
        val channelIn = AudioFormat.CHANNEL_IN_MONO
        val channelOut = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minRecord = AudioRecord.getMinBufferSize(sampleRate, channelIn, encoding)
        val minTrack = AudioTrack.getMinBufferSize(sampleRate, channelOut, encoding)
        val bufferSize = maxOf(minRecord, minTrack, codec.frameBytes * 8)
        // Keep the playback buffer small: buffering is done (adaptively) by
        // the jitter buffer, AudioTrack only needs enough to avoid glitches.
        val trackBufferSize = maxOf(minTrack, codec.frameBytes * 3)

        // VOICE_COMMUNICATION is required for reliable VoIP mic under modern FGS rules.
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            channelIn,
            encoding,
            bufferSize,
        )
        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            stop()
            return false
        }

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelOut)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(trackBufferSize)
            .build()

        if (audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioTrack failed to initialize")
            stop()
            return false
        }

        try {
            audioRecord?.startRecording()
            audioTrack?.play()
        } catch (e: SecurityException) {
            Log.e(TAG, "Microphone access denied — is FGS microphone active?", e)
            stop()
            return false
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Failed to start audio capture/playback", e)
            stop()
            return false
        }

        captureThread = Thread({
            val frame = ShortArray(codec.frameSamples)
            var offset = 0
            while (running.get()) {
                val read = audioRecord?.read(frame, offset, frame.size - offset) ?: break
                if (read < 0) {
                    Log.e(TAG, "AudioRecord.read error=$read")
                    break
                }
                if (read == 0) continue
                offset += read
                if (offset < frame.size) continue
                try {
                    val pcm = when {
                        held.get() -> silenceFrame
                        muted.get() -> silenceFrame
                        else -> frame
                    }
                    recorder?.onLocalFrame(pcm)
                    val opus = codec.encode(pcm)
                    onSendAudio(Protocol.packAudio(callId, opus))
                } catch (e: Exception) {
                    Log.e(TAG, "encode failed", e)
                }
                offset = 0
            }
        }, "siptg-audio-capture").also { it.start() }

        val track = audioTrack
        playoutThread = Thread({
            var lastReport = System.currentTimeMillis()
            while (running.get()) {
                val pcm = if (held.get()) silenceFrame else jitterBuffer.pop()
                if (!held.get()) recorder?.onRemoteFrame(pcm)
                // Blocking write: AudioTrack paces this loop at the device's
                // own playback clock, so clock drift is absorbed by the buffer.
                val written = try {
                    track?.write(pcm, 0, pcm.size) ?: break
                } catch (e: Exception) {
                    Log.e(TAG, "AudioTrack.write failed", e)
                    break
                }
                if (written < 0) {
                    Log.e(TAG, "AudioTrack.write error=$written")
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastReport >= 30_000) {
                    lastReport = now
                    Log.i(TAG, "downlink jitter ${jitterBuffer.stats()}")
                }
            }
        }, "siptg-audio-playout").also {
            it.priority = Thread.MAX_PRIORITY
            it.start()
        }

        return true
    }

    /** Called from the WebSocket thread; never blocks. */
    fun playIncoming(opusPayload: ByteArray) {
        if (!running.get() || held.get()) return
        jitterBuffer.push(opusPayload)
    }

    fun applySpeakerRoute() {
        audioRouter?.applySpeakerRoute()
    }

    fun applyRoute(route: CallAudioRoute) {
        audioRouter?.applyRoute(route)
    }

    fun cycleOutputRoute(): CallAudioRoute {
        return audioRouter?.cycleOutputRoute() ?: CallAudioRoute.EARPIECE
    }

    fun availableRoutes(): List<CallAudioRoute> {
        return audioRouter?.availableRoutes() ?: emptyList()
    }

    fun hasExternalAudioDevice(): Boolean {
        return audioRouter?.hasExternalAudioDevice() ?: false
    }

    fun isSpeakerForced(): Boolean {
        return audioRouter?.isSpeakerForced() ?: false
    }

    fun currentRoute(): CallAudioRoute {
        return audioRouter?.currentRoute() ?: CallAudioRoute.EARPIECE
    }

    fun playDtmfTone(digit: Char) {
        dtmfTonePlayer.play(digit)
    }

    fun setMuted(value: Boolean) {
        muted.set(value)
    }

    fun isMuted(): Boolean = muted.get()

    fun setHeld(value: Boolean) {
        held.set(value)
        if (value) jitterBuffer.clear()
    }

    fun isHeld(): Boolean = held.get()

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        muted.set(false)
        held.set(false)
        captureThread?.interrupt()
        captureThread = null
        val playout = playoutThread
        playoutThread = null
        audioRecord?.run {
            try {
                stop()
            } catch (_: Exception) {
            }
            release()
        }
        audioRecord = null
        audioTrack?.run {
            try {
                // Unblocks a pending write() in the playout thread.
                pause()
                flush()
                stop()
            } catch (_: Exception) {
            }
            try {
                playout?.join(200)
            } catch (_: InterruptedException) {
            }
            release()
        }
        Log.i(TAG, "downlink jitter at end of call: ${jitterBuffer.stats()}")
        jitterBuffer.clear()
        audioTrack = null
        audioRouter?.stop()
        audioRouter = null
        dtmfTonePlayer.stop()
        context.getSystemService(AudioManager::class.java).mode = previousAudioMode
    }

    companion object {
        private const val TAG = "CallAudioSession"
    }
}

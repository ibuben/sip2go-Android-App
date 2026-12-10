package uz.ex.sip2go.audio

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Adaptive jitter buffer for Opus-over-WebSocket voice (mirror of the
 * gateway's app/jitter_buffer.py).
 *
 * Audio arrives over TCP: nothing is lost or reordered, but after every
 * network stall frames come in a burst. Writing them straight into AudioTrack
 * kept that delay for the rest of the call, and clock drift between the
 * server and the phone made it grow. This buffer estimates jitter, keeps a
 * target depth just big enough for it, drains anything above the target by
 * skipping frames (quiet ones first, crossfaded so there is no click) and
 * plays Opus concealment on underrun.
 *
 * Pure Kotlin, no Android dependencies, so it can be unit tested on the JVM.
 * [push] may be called from any thread; [pop] from the playout thread only.
 */
class AdaptiveJitterBuffer(
    private val decode: (ByteArray) -> ShortArray,
    private val conceal: () -> ShortArray,
    private val frameSamples: Int = 160,
    private val frameMs: Int = 20,
    val minFrames: Int = 2,
    val maxFrames: Int = 10,
    private val hardLimitFrames: Int = 20,
    private val silenceRms: Double = 250.0,
    private val speechDropInterval: Int = 5,
    private val maxConcealFrames: Int = 5,
    private val clockMs: () -> Double = { System.nanoTime() / 1_000_000.0 },
) {
    private val lock = Object()
    private val packets = ArrayDeque<ByteArray>()
    private var lastArrivalMs = Double.NaN
    private var jitterMs = 0.0
    private var peakMs = 0.0
    @Volatile
    var target = minFrames
        private set
    private var wanted = minFrames
    private var buffering = true
    private var windowMin = Int.MAX_VALUE
    private var windowPops = 0
    private var excess = 0
    private var sinceDrop = 0
    private var concealRun = 0
    private val fadeSamples = max(1, frameSamples * 5 / frameMs)

    var received = 0L
        private set
    var played = 0L
        private set
    var dropped = 0L
        private set
    var concealed = 0L
        private set
    var underruns = 0L
        private set

    val depth: Int get() = synchronized(lock) { packets.size }

    fun push(packet: ByteArray) {
        if (packet.isEmpty()) return
        val now = clockMs()
        synchronized(lock) {
            received++
            if (!lastArrivalMs.isNaN()) {
                val dev = abs((now - lastArrivalMs) - frameMs)
                jitterMs += (dev - jitterMs) / 16.0
                if (dev > peakMs) peakMs = dev
            }
            lastArrivalMs = now
            packets.addLast(packet)
            while (packets.size > hardLimitFrames) {
                packets.removeFirst()
                dropped++
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            packets.clear()
            buffering = true
            lastArrivalMs = Double.NaN
            resetWindow()
        }
    }

    /** Returns exactly one frame of PCM; call on the playout clock. */
    fun pop(): ShortArray {
        // Decoding happens outside the lock so the network thread never waits
        // on the codec; only the playout thread pops.
        val first: ByteArray
        var second: ByteArray? = null
        var forced = false
        synchronized(lock) {
            peakMs *= 0.993 // ~2 s half-life at 50 pops/s
            updateTarget()
            var size = packets.size
            if (buffering) {
                if (size >= target) {
                    buffering = false
                    resetWindow()
                } else {
                    return concealment()
                }
            }
            if (size == 0) {
                underruns++
                buffering = true
                target = min(maxFrames, target + 1)
                return concealment()
            }
            trackWindow(size)
            first = packets.removeFirst()
            concealRun = 0
            sinceDrop++
            size = packets.size
            forced = size > maxFrames
            if (size > 0 && (excess > 0 || forced)) {
                // Candidate for skipping; decided below once we know loudness.
                second = packets.first()
            }
        }

        var pcm = fit(safeDecode(first))
        val candidate = second
        if (candidate != null) {
            val quiet = rms(pcm) < silenceRms
            if (quiet || forced || sinceDrop >= speechDropInterval) {
                val skipped = synchronized(lock) {
                    if (packets.isNotEmpty() && packets.first() === candidate) {
                        packets.removeFirst()
                        dropped++
                        sinceDrop = 0
                        if (excess > 0) excess--
                        true
                    } else {
                        false
                    }
                }
                if (skipped) {
                    pcm = crossfade(pcm, fit(safeDecode(candidate)))
                }
            }
        }
        synchronized(lock) { played++ }
        return pcm
    }

    fun stats(): String = synchronized(lock) {
        "depth=${packets.size} target=$target jitter=${"%.1f".format(jitterMs)}ms " +
            "peak=${"%.1f".format(peakMs)}ms recv=$received played=$played " +
            "dropped=$dropped concealed=$concealed underruns=$underruns"
    }

    private fun safeDecode(packet: ByteArray): ShortArray =
        try {
            decode(packet)
        } catch (_: Exception) {
            ShortArray(frameSamples)
        }

    private fun concealment(): ShortArray {
        concealed++
        concealRun++
        if (concealRun > maxConcealFrames) return ShortArray(frameSamples)
        return try {
            fit(conceal())
        } catch (_: Exception) {
            ShortArray(frameSamples)
        }
    }

    private fun fit(pcm: ShortArray): ShortArray =
        if (pcm.size == frameSamples) pcm else pcm.copyOf(frameSamples)

    private fun updateTarget() {
        val needMs = max(jitterMs * 3.0, peakMs)
        val w = (1 + ceil(needMs / frameMs).toInt()).coerceIn(minFrames, maxFrames)
        if (w > target) target = w
        wanted = w
    }

    private fun resetWindow() {
        windowMin = Int.MAX_VALUE
        windowPops = 0
    }

    private fun trackWindow(size: Int) {
        windowMin = min(windowMin, size)
        windowPops++
        if (windowPops >= 50) {
            excess = max(0, windowMin - target)
            if (wanted < target) target--
            resetWindow()
        }
    }

    /** First samples of [dst] fade in from [src], the frame that naturally
     *  continues what was already played. */
    private fun crossfade(src: ShortArray, dst: ShortArray): ShortArray {
        val n = min(fadeSamples, min(src.size, dst.size))
        for (i in 0 until n) {
            val w = (i + 1).toDouble() / (n + 1)
            val v = src[i] * (1.0 - w) + dst[i] * w
            dst[i] = v.toInt().coerceIn(-32768, 32767).toShort()
        }
        return dst
    }

    companion object {
        fun rms(pcm: ShortArray): Double {
            if (pcm.isEmpty()) return 0.0
            var sum = 0.0
            for (s in pcm) sum += s.toDouble() * s
            return sqrt(sum / pcm.size)
        }
    }
}

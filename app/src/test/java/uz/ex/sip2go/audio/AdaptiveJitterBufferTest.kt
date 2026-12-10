package uz.ex.sip2go.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Simulated network scenarios (same as the gateway's tests/test_jitter_buffer.py). */
class AdaptiveJitterBufferTest {
    private class Clock { var ms = 0.0 }

    private fun buffer(clock: Clock, loud: Boolean = true) = AdaptiveJitterBuffer(
        decode = { p -> ShortArray(160) { i -> if (p[0].toInt() == 0) 0 else if (i % 2 == 0) 1000 else -1000 } },
        conceal = { ShortArray(160) },
        clockMs = { clock.ms },
    )

    /** Send times (ms) of a 20 ms stream; frames inside the stall arrive at its end. */
    private fun arrivals(seconds: Int, stallAtMs: Double = -1.0, stallMs: Double = 0.0, rate: Double = 1.0): List<Double> {
        val out = ArrayList<Double>()
        var t = 0.0
        while (t < seconds * 1000.0) {
            out += if (t >= stallAtMs && t < stallAtMs + stallMs) stallAtMs + stallMs else t
            t += 20.0 / rate
        }
        return out
    }

    private fun run(jb: AdaptiveJitterBuffer, clock: Clock, seconds: Int, sends: List<Double>, loud: Boolean = true): IntArray {
        val depths = ArrayList<Int>()
        var i = 0
        var tick = 0.0
        while (tick < seconds * 1000.0) {
            while (i < sends.size && sends[i] <= tick) {
                clock.ms = sends[i]
                jb.push(byteArrayOf(if (loud) 1 else 0))
                i++
            }
            clock.ms = tick
            assertEquals(160, jb.pop().size)
            depths += jb.depth
            tick += 20.0
        }
        return depths.toIntArray()
    }

    @Test
    fun burstAfterStallIsDrained() {
        val c = Clock()
        val jb = buffer(c)
        val d = run(jb, c, 30, arrivals(30, 5000.0, 1000.0))
        assertTrue(d.max() > 15)
        assertTrue(d.takeLast(250).max() <= jb.maxFrames)
        assertTrue(d.last() <= jb.target + 1)
    }

    @Test
    fun burstDrainedInSilence() {
        val c = Clock()
        val jb = buffer(c)
        val d = run(jb, c, 20, arrivals(20, 5000.0, 1000.0), loud = false)
        assertTrue(d.takeLast(100).max() <= jb.target + 1)
    }

    @Test
    fun clockDriftDoesNotAccumulate() {
        val c = Clock()
        val jb = buffer(c)
        val d = run(jb, c, 600, arrivals(600, rate = 1.01))
        assertTrue(d.takeLast(1000).max() <= jb.maxFrames)
    }

    @Test
    fun slowSenderIsConcealed() {
        val c = Clock()
        val jb = buffer(c)
        run(jb, c, 120, arrivals(120, rate = 0.99))
        assertTrue(jb.concealed > 0)
        assertTrue(jb.played > 5000)
    }

    @Test
    fun steadyNetworkKeepsSmallDelay() {
        val c = Clock()
        val jb = buffer(c)
        val d = run(jb, c, 20, arrivals(20))
        assertTrue(d.drop(100).max() <= jb.minFrames + 1)
        assertEquals(0L, jb.underruns)
    }
}

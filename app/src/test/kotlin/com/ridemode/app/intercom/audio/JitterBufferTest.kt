package com.ridemode.app.intercom.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {

    @Test
    fun `overflow above 10 drops oldest frames down to target depth 3`() {
        var drops = 0
        val jb = JitterBuffer(targetDepth = 3, maxDepth = 10, onOverflowDrop = { drops += it })

        for (seq in 0L..10L) {
            jb.push(AudioFrame(seq, muted = false, opusPayload = byteArrayOf(1, 2)))
        }
        // Pushing 11th frame triggers drop down to targetDepth=3 (8 dropped).
        assertEquals(3, jb.depth())
        assertEquals(8, drops)

        val first = jb.pop()
        assertTrue(first is JitterPop.Frame)
        assertEquals(8L, (first as JitterPop.Frame).frame.seq)
    }

    @Test
    fun `underrun emits up to 2 plc frames then silence`() {
        var underruns = 0
        val jb = JitterBuffer(targetDepth = 3, maxDepth = 10, maxPlcFrames = 2, onUnderrun = { underruns++ })

        // Prime with 3 frames (seq 0, 1, 2)
        for (seq in 0L..2L) {
            jb.push(AudioFrame(seq, muted = false, opusPayload = byteArrayOf(9)))
        }
        assertTrue(jb.pop() is JitterPop.Frame)
        assertTrue(jb.pop() is JitterPop.Frame)
        assertTrue(jb.pop() is JitterPop.Frame)

        // Buffer is now empty: 2 PLC frames then Silence
        assertEquals(JitterPop.Plc, jb.pop())
        assertEquals(JitterPop.Plc, jb.pop())
        assertEquals(JitterPop.Silence, jb.pop())
        assertEquals(3, underruns)
    }
}

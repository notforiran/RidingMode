package com.ridemode.app.intercom.core

import com.ridemode.app.intercom.audio.IntercomTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToneArbiterTest {

    @Test
    fun `never plays disconnect before first up and plays first connect immediately`() {
        var now = 1_000L
        val arbiter = ToneArbiter(now = { now })

        assertNull(arbiter.onLinkState(false))
        assertEquals(IntercomTone.CONNECT, arbiter.onLinkState(true))
    }

    @Test
    fun `flapping at edge of range enforces 4s minimum interval and ends matching current state`() {
        var now = 10_000L
        val arbiter = ToneArbiter(now = { now })

        assertEquals(IntercomTone.CONNECT, arbiter.onLinkState(true))

        // Flaps down/up every 1s inside 4s cooldown: must not emit extra tones yet.
        now = 11_000L
        assertNull(arbiter.onLinkState(false))
        now = 12_000L
        assertNull(arbiter.onLinkState(true))
        now = 13_000L
        assertNull(arbiter.onLinkState(false))

        // At 14_000 ms (4s elapsed), 500 ms timer evaluates and plays DISCONNECT to match current DOWN state.
        now = 14_000L
        assertEquals(IntercomTone.DISCONNECT, arbiter.evaluate(now))
        // Repeated evaluation in same state produces no duplicate tone.
        now = 14_500L
        assertNull(arbiter.evaluate(now))
    }
}

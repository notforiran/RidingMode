package com.ridemode.app.core

import com.ridemode.app.state.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserTest {

    @Test
    fun `play music and post-wake window work cleanly`() {
        val playMusic = CommandParser.parseListening(SpeechHypothesis("ride play music", 0.6f, 0.6f), includeEndCall = false)
        assertEquals(ParseResult.Matched(VoiceCommand.Play), playMusic)

        val postWakePlay = CommandParser.parseListening(
            SpeechHypothesis("play music", 0.6f, 0.6f),
            includeEndCall = false,
            allowWithoutWake = true,
        )
        assertEquals(ParseResult.Matched(VoiceCommand.Play), postWakePlay)

        val postWakeCall = CommandParser.parseListening(
            SpeechHypothesis("call mom", 0.6f, 0.6f),
            includeEndCall = false,
            allowWithoutWake = true,
        )
        assertEquals(ParseResult.Matched(VoiceCommand.Call("mom")), postWakeCall)

        // Early partial dispatch works immediately on known contacts & play music, but waits on ambiguous prefix "ride stop"
        assertEquals(
            VoiceCommand.Play,
            CommandParser.parseEarlyPartial("ride play music", includeEndCall = false, knownContactTokens = setOf("mom")),
        )
        assertEquals(
            VoiceCommand.Call("mom"),
            CommandParser.parseEarlyPartial("ride call mom", includeEndCall = false, knownContactTokens = setOf("mom")),
        )
        assertNull(
            CommandParser.parseEarlyPartial("ride stop", includeEndCall = false, knownContactTokens = emptySet()),
        )
        assertNull(
            CommandParser.parseEarlyPartial("ride call", includeEndCall = false, knownContactTokens = setOf("mom")),
        )
    }

    @Test
    fun `unprefixed speech is rejected`() {
        val res = CommandParser.parseListening(SpeechHypothesis("stop", 0.9f, 0.9f), includeEndCall = true)
        assertEquals(ParseResult.Rejected(RejectReason.MISSING_WAKE_WORD), res)
    }

    @Test
    fun `ride stop vs ride stop music are distinct whole phrases`() {
        val off = CommandParser.parseListening(SpeechHypothesis("ride stop", 0.9f, 0.9f), includeEndCall = true)
        val pause = CommandParser.parseListening(SpeechHypothesis("ride stop music", 0.9f, 0.9f), includeEndCall = true)
        assertEquals(ParseResult.Matched(VoiceCommand.StopRide), off)
        assertEquals(ParseResult.Matched(VoiceCommand.Pause), pause)
    }

    @Test
    fun `end call is rejected when capability is unsupported`() {
        val res = CommandParser.parseListening(SpeechHypothesis("ride end call", 0.95f, 0.95f), includeEndCall = false)
        assertEquals(ParseResult.Rejected(RejectReason.NOT_IN_CATALOG), res)

        val ok = CommandParser.parseListening(SpeechHypothesis("ride end call", 0.95f, 0.95f), includeEndCall = true)
        assertEquals(ParseResult.Matched(VoiceCommand.EndCall), ok)
    }

    @Test
    fun `low confidence and unk are rejected`() {
        val low = CommandParser.parseListening(SpeechHypothesis("ride next", 0.2f, 0.35f), includeEndCall = true)
        assertEquals(ParseResult.Rejected(RejectReason.LOW_CONFIDENCE), low)

        val unk = CommandParser.parseListening(SpeechHypothesis("[unk]", 0.9f, 0.9f), includeEndCall = true)
        assertEquals(ParseResult.Rejected(RejectReason.EMPTY_OR_UNK), unk)
    }

    @Test
    fun `call command extracts target name`() {
        val res = CommandParser.parseListening(SpeechHypothesis("ride call john doe", 0.85f, 0.88f), includeEndCall = false)
        assertEquals(ParseResult.Matched(VoiceCommand.Call("john doe")), res)
    }

    @Test
    fun `response windows accept restricted phrases without Ride prefix`() {
        assertEquals(
            WindowCommand.Answer,
            CommandParser.parseWindow(SpeechHypothesis("pick up", 0.9f, 0.9f), WindowKind.INCOMING_CALL),
        )
        assertEquals(
            WindowCommand.Reject,
            CommandParser.parseWindow(SpeechHypothesis("decline", 0.9f, 0.9f), WindowKind.INCOMING_CALL),
        )
        assertNull(
            CommandParser.parseWindow(SpeechHypothesis("yes", 0.9f, 0.9f), WindowKind.INCOMING_CALL),
        )
        assertEquals(
            WindowCommand.First,
            CommandParser.parseWindow(SpeechHypothesis("first", 0.9f, 0.9f), WindowKind.AMBIGUITY),
        )
        assertEquals(
            WindowCommand.Two,
            CommandParser.parseWindow(SpeechHypothesis("two", 0.9f, 0.9f), WindowKind.SIM_CHOICE),
        )
        assertEquals(
            WindowCommand.One,
            CommandParser.parseWindowEarlyPartial("sim one", WindowKind.SIM_CHOICE),
        )
        assertEquals(
            WindowCommand.Yes,
            CommandParser.parseWindow(SpeechHypothesis("yes", 0.9f, 0.9f), WindowKind.CONFIRM),
        )
    }

    @Test
    fun `duplicate command guard debounces within window`() {
        var now = 1_000L
        val guard = DuplicateCommandGuard(windowMs = 1_500L, now = { now })
        assertTrue(guard.shouldAccept("NEXT"))
        now = 2_000L
        assertFalse(guard.shouldAccept("NEXT"))
        assertTrue(guard.shouldAccept("PAUSE"))
        now = 4_000L
        assertTrue(guard.shouldAccept("PAUSE"))
    }

    @Test
    fun `grammar builder includes unk and respects includeEndCall`() {
        val withoutEnd = GrammarBuilder.listeningPhrases(listOf("Ali Reza"), includeEndCall = false)
        assertTrue(withoutEnd.contains("[unk]"))
        assertTrue(withoutEnd.contains("ride call ali reza"))
        assertFalse(withoutEnd.contains("ride end call"))

        val withEnd = GrammarBuilder.listeningPhrases(emptyList(), includeEndCall = true)
        assertTrue(withEnd.contains("ride end call"))
    }

    @Test
    fun `repeated wake prefix still matches command`() {
        val full = CommandParser.parseListening(SpeechHypothesis("ride ride next", 0.85f, 0.9f), includeEndCall = false)
        assertEquals(ParseResult.Matched(VoiceCommand.Next), full)
        val partial = CommandParser.parseEarlyPartial("ride ride next", includeEndCall = false, knownContactTokens = emptySet())
        assertEquals(VoiceCommand.Next, partial)
    }

    @Test
    fun `auto input source uses bt mic when idle or paused and phone mic for stereo music until wake`() {
        val auto = com.ridemode.app.settings.InputSource.AUTO
        // Music not playing -> BT mic always on when connected
        assertTrue(auto.shouldUseEarbudMic(earbudsConnected = true, musicPlaying = false, windowOrWakeActive = false))
        assertTrue(auto.shouldUseEarbudMic(earbudsConnected = true, musicPlaying = false, windowOrWakeActive = true))
        // Music playing -> Phone mic for Stereo until Ride / response window wakes BT mic
        assertFalse(auto.shouldUseEarbudMic(earbudsConnected = true, musicPlaying = true, windowOrWakeActive = false))
        assertTrue(auto.shouldUseEarbudMic(earbudsConnected = true, musicPlaying = true, windowOrWakeActive = true))
        // Earbuds disconnected -> never BT mic
        assertFalse(auto.shouldUseEarbudMic(earbudsConnected = false, musicPlaying = false, windowOrWakeActive = true))

        val alwaysBt = com.ridemode.app.settings.InputSource.EARBUD_MIC
        assertTrue(alwaysBt.shouldUseEarbudMic(earbudsConnected = true, musicPlaying = true, windowOrWakeActive = false))
        assertFalse(alwaysBt.shouldUseEarbudMic(earbudsConnected = false, musicPlaying = false, windowOrWakeActive = true))

        val phoneOnly = com.ridemode.app.settings.InputSource.PHONE_MIC
        assertFalse(phoneOnly.shouldUseEarbudMic(earbudsConnected = true, musicPlaying = false, windowOrWakeActive = true))
        assertFalse(phoneOnly.shouldUseEarbudMic(earbudsConnected = true, musicPlaying = true, windowOrWakeActive = true))
    }
}

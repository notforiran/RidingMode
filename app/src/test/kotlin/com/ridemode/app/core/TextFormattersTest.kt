package com.ridemode.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFormattersTest {

    @Test
    fun `non-Latin detection works for Persian and English`() {
        assertTrue(TextFormatters.isMostlyLatin("John Smith"))
        assertFalse(TextFormatters.isMostlyLatin("علی رضایی"))
    }

    @Test
    fun `digit formatter speaks number digit by digit`() {
        assertEquals("plus 9 8 9 1 2", TextFormatters.formatDigitsForSpeech("+98 912"))
    }

    @Test
    fun `notification formatter caps Latin text and hides non-Latin body`() {
        val longBody = "a".repeat(200)
        val formatted = TextFormatters.formatNotification("Telegram", "Alex", longBody, maxChars = 140)
        assertTrue(formatted.length <= 140)
        assertTrue(formatted.startsWith("Telegram: Alex says "))

        val persian = TextFormatters.formatNotification("Telegram", "علی", "سلام خوبی؟")
        assertEquals("New message from Telegram", persian)

        val latinSenderPersianBody = TextFormatters.formatNotification("Telegram", "Alex", "سلام")
        assertEquals("New message from Telegram, from Alex", latinSenderPersianBody)
    }
}

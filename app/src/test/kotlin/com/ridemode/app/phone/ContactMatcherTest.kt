package com.ridemode.app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactMatcherTest {

    private val contacts = listOf(
        ContactEntry("k1", "John Smith", "john smith", "+1001"),
        ContactEntry("k2", "John Doe", "john doe", "+1002"),
        ContactEntry("k3", "Sarah Connor", "sarah connor", "+1003"),
        ContactEntry("k4", "مادر", "", "+989120001122"),
    )

    @Test
    fun `exact single match is confident`() {
        val res = ContactMatcher.match("sarah connor", contacts, emptyMap())
        assertEquals(MatchDecision.Confident(contacts[2]), res)
    }

    @Test
    fun `multiple token matches return ambiguous`() {
        val res = ContactMatcher.match("john", contacts, emptyMap())
        assertEquals(MatchDecision.Ambiguous(contacts[0], contacts[1]), res)
    }

    @Test
    fun `alias resolves non-Latin contact confidently`() {
        val res = ContactMatcher.match("mom", contacts, mapOf("mom" to "k4"))
        assertEquals(MatchDecision.Confident(contacts[3]), res)
    }

    @Test
    fun `minor typo returns low confidence instead of confident`() {
        val res = ContactMatcher.match("sarah conor", contacts, emptyMap())
        assertTrue(res is MatchDecision.LowConfidence)
        assertEquals(contacts[2], (res as MatchDecision.LowConfidence).candidate)
    }

    @Test
    fun `unrelated query returns none`() {
        val res = ContactMatcher.match("alexander", contacts, emptyMap())
        assertEquals(MatchDecision.None, res)
    }
}

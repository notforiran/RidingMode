package com.ridemode.app.core

object TextFormatters {

    /**
     * Returns true when the string is predominantly Latin letters/digits/punctuation
     * and safe for the English TTS engine to pronounce.
     */
    fun isMostlyLatin(text: String): Boolean {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return true
        val latinCount = letters.count { it in 'A'..'Z' || it in 'a'..'z' || it in '\u00C0'..'\u024F' }
        return latinCount * 2 >= letters.length
    }

    /** Formats a phone number so TTS speaks it digit by digit (e.g. "+1 234" -> "plus 1 2 3 4"). */
    fun formatDigitsForSpeech(number: String): String {
        val tokens = mutableListOf<String>()
        for (ch in number) {
            when {
                ch == '+' -> tokens.add("plus")
                ch.isDigit() -> tokens.add(ch.toString())
            }
        }
        return tokens.joinToString(" ")
    }

    /**
     * Formats an incoming notification for TTS per SPEC:
     * - Mostly Latin: "`<App>`: `<sender>` says `<text>`" capped around 140 chars.
     * - Mostly non-Latin: "New message from `<App>`" (+ sender only if Latin).
     */
    fun formatNotification(
        appLabel: String,
        sender: String?,
        body: String?,
        maxChars: Int = 140,
    ): String {
        val safeApp = appLabel.trim().ifEmpty { "App" }
        val cleanSender = sender?.trim()?.takeIf { it.isNotEmpty() }
        val cleanBody = body?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }

        if (cleanBody == null || !isMostlyLatin(cleanBody)) {
            return if (cleanSender != null && isMostlyLatin(cleanSender)) {
                "New message from $safeApp, from $cleanSender"
            } else {
                "New message from $safeApp"
            }
        }

        val prefix = if (cleanSender != null && isMostlyLatin(cleanSender)) {
            "$safeApp: $cleanSender says "
        } else {
            "$safeApp says "
        }
        val full = prefix + cleanBody
        return if (full.length <= maxChars) full else full.take(maxChars - 3).trimEnd() + "..."
    }
}

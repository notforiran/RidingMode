package com.ridemode.app.phone

import com.ridemode.app.core.GrammarBuilder
import kotlin.math.max
import kotlin.math.min

data class ContactEntry(
    val lookupKey: String,
    val displayName: String,
    val normalizedName: String,
    val phoneNumber: String,
)

sealed interface MatchDecision {
    data class Confident(val entry: ContactEntry) : MatchDecision
    data class Ambiguous(val first: ContactEntry, val second: ContactEntry) : MatchDecision
    data class LowConfidence(val candidate: ContactEntry) : MatchDecision
    data object None : MatchDecision
}

/**
 * Pure-Kotlin contact matcher supporting exact Latin names, user aliases, disambiguation
 * for 2+ hits, and fuzzy low-confidence confirmation. Never places a call on an uncertain match.
 */
object ContactMatcher {

    fun match(
        query: String,
        contacts: List<ContactEntry>,
        aliases: Map<String, String>,
    ): MatchDecision {
        val normQuery = GrammarBuilder.normalizeTokens(query)
        if (normQuery.isEmpty()) return MatchDecision.None

        // 1. Exact alias hit -> confident
        val aliasLookupKey = aliases[normQuery]
        if (aliasLookupKey != null) {
            val aliased = contacts.firstOrNull { it.lookupKey == aliasLookupKey }
            if (aliased != null) return MatchDecision.Confident(aliased)
        }

        // Deduplicate by lookupKey so multi-number contacts don't self-collide on the same name.
        val distinct = contacts.distinctBy { it.lookupKey }

        // 2. Exact normalized full name match
        val exactHits = distinct.filter { it.normalizedName == normQuery }
        when (exactHits.size) {
            1 -> return MatchDecision.Confident(exactHits[0])
            in 2..Int.MAX_VALUE -> return MatchDecision.Ambiguous(exactHits[0], exactHits[1])
        }

        // 3. Token / prefix match (e.g. "John" matching "John Smith" and "John Doe")
        val tokenHits = distinct.filter { entry ->
            val tokens = entry.normalizedName.split(' ')
            tokens.any { it == normQuery } || entry.normalizedName.startsWith("$normQuery ")
        }
        when (tokenHits.size) {
            1 -> return MatchDecision.Confident(tokenHits[0])
            in 2..Int.MAX_VALUE -> return MatchDecision.Ambiguous(tokenHits[0], tokenHits[1])
        }

        // 4. Fuzzy similarity -> LowConfidence confirmation only
        var bestEntry: ContactEntry? = null
        var bestScore = 0.0
        for (entry in distinct) {
            val score = similarity(normQuery, entry.normalizedName)
            if (score > bestScore) {
                bestScore = score
                bestEntry = entry
            }
        }
        return if (bestEntry != null && bestScore >= 0.72) {
            MatchDecision.LowConfidence(bestEntry)
        } else {
            MatchDecision.None
        }
    }

    internal fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val maxLen = max(a.length, b.length)
        val dist = levenshtein(a, b)
        return 1.0 - (dist.toDouble() / maxLen)
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prev
                else 1 + min(prev, min(dp[j], dp[j - 1]))
                prev = temp
            }
        }
        return dp[b.length]
    }
}

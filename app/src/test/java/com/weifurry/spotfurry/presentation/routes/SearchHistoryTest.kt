package com.weifurry.spotfurry.presentation.routes

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchHistoryTest {

    @Test
    fun recordsMostRecentFirstDeduplicatesCaseInsensitivelyAndCapsSize() {
        var items = emptyList<String>()
        items = SearchHistory.record(items, "  ")
        assertEquals(emptyList<String>(), items)

        items = SearchHistory.record(items, "IGOR")
        items = SearchHistory.record(items, "Tyler")
        items = SearchHistory.record(items, "igor")
        assertEquals(listOf("igor", "Tyler"), items)

        val capped = (1..12).fold(emptyList<String>()) { acc, i ->
            SearchHistory.record(acc, "song $i", maxSize = 5)
        }
        assertEquals(listOf("song 12", "song 11", "song 10", "song 9", "song 8"), capped)
    }

    @Test
    fun encodesDecodesAndRemovesCleanly() {
        val encoded = SearchHistory.encode(listOf("Alpha\nBeta", "Gamma"))
        val decoded = SearchHistory.decode(encoded)
        assertEquals(listOf("Alpha Beta", "Gamma"), decoded)
        assertEquals(listOf("Gamma"), SearchHistory.remove(decoded, "alpha beta"))
    }
}

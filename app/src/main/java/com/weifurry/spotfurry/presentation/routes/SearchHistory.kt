package com.weifurry.spotfurry.presentation.routes

import android.content.Context

internal object SearchHistory {
    const val DEFAULT_MAX = 8

    fun record(existing: List<String>, rawTerm: String, maxSize: Int = DEFAULT_MAX): List<String> {
        val clean = rawTerm.trim()
        if (clean.isEmpty() || maxSize <= 0) return existing.take(maxSize.coerceAtLeast(0))
        return buildList {
            add(clean)
            for (item in existing) {
                val trimmed = item.trim()
                if (trimmed.isNotEmpty() && !trimmed.equals(clean, ignoreCase = true)) {
                    add(trimmed)
                }
                if (size >= maxSize) break
            }
        }
    }

    fun remove(existing: List<String>, term: String): List<String> =
        existing.filterNot { it.equals(term.trim(), ignoreCase = true) }

    fun encode(items: List<String>): String =
        items.joinToString("\n") { it.replace("\n", " ").trim() }

    fun decode(raw: String?): List<String> =
        raw.orEmpty().split("\n").map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
}

internal class SearchHistoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<String> = SearchHistory.decode(prefs.getString(KEY_HISTORY, null))

    fun record(term: String): List<String> {
        val updated = SearchHistory.record(load(), term)
        prefs.edit().putString(KEY_HISTORY, SearchHistory.encode(updated)).apply()
        return updated
    }

    fun clear(): List<String> {
        prefs.edit().remove(KEY_HISTORY).apply()
        return emptyList()
    }

    private companion object {
        const val PREFS_NAME = "spotfurry_search_history"
        const val KEY_HISTORY = "recent_terms"
    }
}

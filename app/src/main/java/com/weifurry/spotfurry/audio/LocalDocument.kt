package com.weifurry.spotfurry.audio

import java.net.URI

/** Selected by the user for this process only. Never write the URI to a log or saved state. */
internal class LocalDocument private constructor(val location: String, val title: String) {
    override fun toString() = "LocalDocument"

    companion object {
        fun selected(location: String?, label: String?): LocalDocument? {
            if (location == null || location.length !in 1..8192) return null
            val uri = runCatching { URI(location) }.getOrNull() ?: return null
            if (uri.scheme != "content" || uri.rawAuthority.isNullOrBlank() || uri.rawPath.isNullOrBlank()) return null
            val title = label.orEmpty().filterNot(Char::isISOControl).trim().take(96).ifBlank { "本地音频" }
            return LocalDocument(location, title)
        }
    }
}

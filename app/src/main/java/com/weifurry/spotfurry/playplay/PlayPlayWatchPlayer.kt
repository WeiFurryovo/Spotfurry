package com.weifurry.spotfurry.playplay

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.weifurry.spotfurry.audio.LocalAudioService
import com.weifurry.spotfurry.playback.AuthorizedSpotifyPlayer
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridges [AuthorizedSpotifyPlayer] to [LocalAudioService] via Media3 SessionCommand
 * using the user-opted-in PlayPlay v5 Desktop API pipeline.
 */
internal class PlayPlayWatchPlayer(
    context: Context,
    private val store: PlayPlayDesktopStore = AndroidPlayPlayDesktopStore(context),
    private val crypto: PlayPlayCryptoBridge = PlayPlayNative
) : AuthorizedSpotifyPlayer {
    private val appContext = context.applicationContext
    private val metadataCache = ConcurrentHashMap<String, Pair<String, String>>()

    override val requiresWebSession: Boolean get() = false

    fun rememberMetadata(trackId: String, title: String, artist: String) {
        if (metadataCache.size > 128) metadataCache.clear()
        metadataCache[trackId] = title to artist
    }

    override fun canStart(trackId: String, account: Long): Boolean {
        if (!trackId.matches(TRACK_ID_REGEX)) return false
        if (!store.isEnabled()) return false
        if (!crypto.isAvailable) return false
        val creds = runCatching { store.loadCredentials() }.getOrNull() ?: return false
        return creds.refreshToken.isNotBlank() && creds.dpopPrivateKeyPem.isNotBlank()
    }

    override fun requestStart(trackId: String, account: Long): Boolean {
        if (!canStart(trackId, account)) return false
        val (title, artist) = metadataCache[trackId] ?: ("Spotify 曲目" to "Spotify")
        val args = Bundle().apply {
            putString(LocalAudioService.EXTRA_TRACK_ID, trackId)
            putString(LocalAudioService.EXTRA_TITLE, title)
            putString(LocalAudioService.EXTRA_ARTIST, artist)
        }
        val token = SessionToken(appContext, ComponentName(appContext, LocalAudioService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        future.addListener(
            {
                val controller = try {
                    future.get()
                } catch (_: Exception) {
                    return@addListener
                }
                val command = SessionCommand(LocalAudioService.ACTION_PLAYPLAY_START, Bundle.EMPTY)
                val resultFuture = controller.sendCustomCommand(command, args)
                resultFuture.addListener(
                    { MediaController.releaseFuture(future) },
                    ContextCompat.getMainExecutor(appContext)
                )
            },
            ContextCompat.getMainExecutor(appContext)
        )
        return true
    }

    private companion object {
        val TRACK_ID_REGEX = Regex("[A-Za-z0-9]{22}")
    }
}

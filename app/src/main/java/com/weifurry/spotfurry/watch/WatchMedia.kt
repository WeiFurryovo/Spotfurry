package com.weifurry.spotfurry.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import androidx.core.app.ServiceCompat
import com.weifurry.spotfurry.R
import com.weifurry.spotfurry.data.spotify.spotifyCovers
import com.weifurry.spotfurry.presentation.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class WatchMedia(
    private val service: Service,
    private val scope: CoroutineScope,
    private val control: (WatchAction, Long) -> Unit
) {
    private val notifications = service.getSystemService(NotificationManager::class.java)
    private val media = MediaSession(service, "Spotfurry Watch")
    private val open = PendingIntent.getActivity(service, 0,
        Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private var last: WatchStatus? = null
    private var artwork: Bitmap? = null
    private var loading: Job? = null

    init {
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Spotify 手表播放",
            NotificationManager.IMPORTANCE_LOW).apply { setSound(null, null); setShowBadge(false) })
        media.setSessionActivity(open)
        media.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = control(WatchAction.RESUME, 0L)
            override fun onPause() = control(WatchAction.PAUSE, 0L)
            override fun onStop() = control(WatchAction.STOP, 0L)
            override fun onSkipToNext() = control(WatchAction.NEXT, 0L)
            override fun onSkipToPrevious() = control(WatchAction.PREVIOUS, 0L)
            override fun onSeekTo(pos: Long) = control(WatchAction.SEEK, pos)
        })
    }

    fun render(status: WatchStatus) {
        val previous = last
        last = status
        val newSong = previous?.song != status.song
        if (newSong) {
            artwork = null
            loading?.cancel()
            val url = status.song.coverUrl
            if (url != null) loading = scope.launch {
                val bitmap = spotifyCovers.load(url, spotifyCovers.generation.value) ?: return@launch
                val current = last ?: return@launch
                if (current.song != status.song) return@launch
                artwork = bitmap
                metadata(current)
                notifications.notify(NOTIFICATION, notification(current))
            }
        }
        if (newSong || previous.duration != status.duration) metadata(status)
        val state = when (status.stage) {
            WatchStage.PLAYING -> PlaybackState.STATE_PLAYING
            WatchStage.PAUSED -> PlaybackState.STATE_PAUSED
            WatchStage.STARTING, WatchStage.BUFFERING -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_CONNECTING
        }
        var actions = PlaybackState.ACTION_STOP
        if (status.allows(WatchAction.RESUME)) actions = actions or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE
        if (status.allows(WatchAction.PAUSE)) actions = actions or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
        if (status.allows(WatchAction.PREVIOUS)) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (status.allows(WatchAction.NEXT)) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        if (status.allows(WatchAction.SEEK)) actions = actions or PlaybackState.ACTION_SEEK_TO
        media.setPlaybackState(PlaybackState.Builder().setActions(actions)
            .setState(state, status.position, if (state == PlaybackState.STATE_PLAYING) 1f else 0f).build())
        if (status.transport && !media.isActive) media.isActive = true
        if (previous == null) {
            ServiceCompat.startForeground(service, NOTIFICATION, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else if (newSong || previous.stage != status.stage || previous.request !== status.request ||
            status.allows(status.toggle) != previous.allows(previous.toggle)) {
            notifications.notify(NOTIFICATION, notification(status))
        }
    }

    private fun metadata(status: WatchStatus) {
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, status.song.name)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, status.song.artists)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, status.duration)
        artwork?.let { builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        media.setMetadata(builder.build())
    }

    private fun notification(status: WatchStatus): Notification {
        val builder = Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_spotfurry).setContentIntent(open)
            .setContentTitle(status.song.name)
            .setContentText("Spotify · 手表 · ${status.stage.title}")
            .setCategory(Notification.CATEGORY_TRANSPORT).setOnlyAlertOnce(true).setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setShowWhen(false)
        artwork?.let { builder.setLargeIcon(it) }
        val style = Notification.MediaStyle().setMediaSession(media.sessionToken)
        if (status.allows(status.toggle)) {
            val play = status.toggle == WatchAction.RESUME
            builder.addAction(button(status, status.toggle, if (play) "继续" else "暂停",
                if (play) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause))
            style.setShowActionsInCompactView(0, 1)
        } else style.setShowActionsInCompactView(0)
        builder.addAction(button(status, WatchAction.STOP, "停止", android.R.drawable.ic_menu_close_clear_cancel))
        return builder.setStyle(style).build()
    }

    private fun button(status: WatchStatus, action: WatchAction, label: String, icon: Int): Notification.Action {
        val intent = Intent(service, SpotifyWatchService::class.java).setAction(action.name)
            .putExtra(SpotifyWatchService.TICKET, status.request.number)
        val pending = PendingIntent.getService(service, status.request.number.toInt(), intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(service, icon), label, pending).build()
    }

    fun close() {
        last = null
        loading?.cancel()
        media.isActive = false
        media.release()
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        notifications.cancel(NOTIFICATION)
    }

    private companion object {
        const val CHANNEL = "spotify_watch"
        const val NOTIFICATION = 4206
    }
}

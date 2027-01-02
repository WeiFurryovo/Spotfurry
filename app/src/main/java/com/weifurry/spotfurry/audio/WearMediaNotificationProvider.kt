package com.weifurry.spotfurry.audio

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.google.common.collect.ImmutableList
import com.weifurry.spotfurry.R

/**
 * Publishes Wear OS Ongoing Activity metadata on the Media3 foreground playback notification
 * so the watch face displays the active playback indicator and returns directly to Spotfurry.
 */
@UnstableApi
internal class WearMediaNotificationProvider(
    private val appContext: Context
) : DefaultMediaNotificationProvider(appContext) {
    init {
        setSmallIcon(R.drawable.ic_spotfurry)
    }

    override fun addNotificationActions(
        mediaSession: MediaSession,
        mediaButtons: ImmutableList<CommandButton>,
        builder: NotificationCompat.Builder,
        actionFactory: MediaNotification.ActionFactory
    ): IntArray {
        val compact = super.addNotificationActions(mediaSession, mediaButtons, builder, actionFactory)
        runCatching {
            val touchIntent = mediaSession.sessionActivity ?: return@runCatching
            val metadata = mediaSession.player.mediaMetadata
            val title = metadata.title?.toString()?.trim().orEmpty().ifBlank { "Spotfurry" }
            val artist = metadata.artist?.toString()?.trim().orEmpty()
            val statusText = if (artist.isNotBlank()) "$title · $artist" else title
            val ongoingStatus = Status.Builder()
                .addTemplate(statusText)
                .build()
            OngoingActivity.Builder(appContext, DEFAULT_NOTIFICATION_ID, builder)
                .setStaticIcon(R.drawable.ic_spotfurry)
                .setTouchIntent(touchIntent)
                .setStatus(ongoingStatus)
                .build()
                .apply(appContext)
        }
        return compact
    }
}

package com.weifurry.spotfurry.wear

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.weifurry.spotfurry.R
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.LaunchNavigationBus
import com.weifurry.spotfurry.presentation.MainActivity

internal object SpotfurryWearSync {
    fun requestUpdates(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            ComplicationDataSourceUpdateRequester.create(
                appContext,
                ComponentName(appContext, SpotfurryComplicationService::class.java)
            ).requestUpdateAll()
        }
        runCatching {
            TileService.getUpdater(appContext).requestUpdate(SpotfurryTileService::class.java)
        }
    }
}

class SpotfurryComplicationService : SuspendingComplicationDataSourceService() {
    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        buildData(type = type, label = "Spotfurry", tapAction = null)

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val active = watchPlayback.active.value
        val label = when {
            active != null && active.track.phase == WatchPhase.PLAYING -> active.track.title.ifBlank { "正在播放" }
            active != null && active.track.phase == WatchPhase.PAUSED -> "已暂停"
            else -> "Spotfurry"
        }
        return buildData(
            type = request.complicationType,
            label = label,
            tapAction = launchPlayerPendingIntent()
        )
    }

    private fun buildData(
        type: ComplicationType,
        label: String,
        tapAction: PendingIntent?
    ): ComplicationData? {
        val icon = Icon.createWithResource(this, R.drawable.ic_spotfurry)
        val desc = PlainComplicationText.Builder("打开 Spotfurry").build()
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = PlainComplicationText.Builder(label.take(16)).build(),
                contentDescription = desc
            )
                .setMonochromaticImage(MonochromaticImage.Builder(icon).build())
                .setTapAction(tapAction)
                .build()
            ComplicationType.SMALL_IMAGE -> SmallImageComplicationData.Builder(
                smallImage = SmallImage.Builder(icon, SmallImageType.ICON).build(),
                contentDescription = desc
            )
                .setTapAction(tapAction)
                .build()
            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(
                monochromaticImage = MonochromaticImage.Builder(icon).build(),
                contentDescription = desc
            )
                .setTapAction(tapAction)
                .build()
            else -> null
        }
    }

    private fun launchPlayerPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(LaunchNavigationBus.EXTRA_DEST, LaunchNavigationBus.DEST_PLAYER)
        }
        return PendingIntent.getActivity(
            this,
            1001,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}

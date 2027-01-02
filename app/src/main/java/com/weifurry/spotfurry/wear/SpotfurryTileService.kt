package com.weifurry.spotfurry.wear

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material.Chip
import androidx.wear.protolayout.material.ChipColors
import androidx.wear.protolayout.material.CompactChip
import androidx.wear.protolayout.material.Text
import androidx.wear.protolayout.material.Typography
import androidx.wear.protolayout.material.layouts.PrimaryLayout
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.LaunchNavigationBus
import com.weifurry.spotfurry.presentation.MainActivity

private const val RESOURCES_VERSION = "1"
private const val COLOR_EMERALD = 0xFF1ED760.toInt()
private const val COLOR_PILL_DARK = 0xFF1A1A1A.toInt()
private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
private const val COLOR_BLACK = 0xFF000000.toInt()
private const val COLOR_TEXT_SECONDARY = 0xFFB3B3B3.toInt()

class SpotfurryTileService : TileService() {

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val deviceParams = requestParams.deviceConfiguration
        val active = watchPlayback.active.value
        val playingTitle = active?.track?.title?.trim()?.takeIf { it.isNotEmpty() }
        val playingSubtitle = when (active?.track?.phase) {
            WatchPhase.PLAYING -> active.track.artist.ifBlank { "正在播放" }
            WatchPhase.PAUSED -> "已暂停 · ${active.track.artist.ifBlank { "点击继续" }}"
            else -> null
        }

        val headerText = Text.Builder(this, playingTitle ?: "Spotfurry")
            .setTypography(Typography.TYPOGRAPHY_TITLE3)
            .setColor(argb(if (playingTitle != null) COLOR_EMERALD else COLOR_WHITE))
            .setMaxLines(1)
            .build()

        val likedChip = Chip.Builder(this, launchClickable(LaunchNavigationBus.DEST_LIKED, "tile_liked"), deviceParams)
            .setWidth(expand())
            .setPrimaryLabelContent("已点赞的歌曲")
            .setSecondaryLabelContent(playingSubtitle ?: "快速打开收藏")
            .setChipColors(ChipColors(argb(COLOR_PILL_DARK), argb(COLOR_WHITE)))
            .build()

        val homeChip = Chip.Builder(this, launchClickable(LaunchNavigationBus.DEST_HOME, "tile_home"), deviceParams)
            .setWidth(expand())
            .setPrimaryLabelContent("浏览主页")
            .setChipColors(ChipColors(argb(COLOR_PILL_DARK), argb(COLOR_TEXT_SECONDARY)))
            .build()

        val content = LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .addContent(likedChip)
            .addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(6f)).build())
            .addContent(homeChip)
            .build()

        val primaryChip = CompactChip.Builder(
            this,
            if (playingTitle != null) "返回播放器" else "打开播放器",
            launchClickable(LaunchNavigationBus.DEST_PLAYER, "tile_player"),
            deviceParams
        )
            .setChipColors(ChipColors(argb(COLOR_EMERALD), argb(COLOR_BLACK)))
            .build()

        val layout = PrimaryLayout.Builder(deviceParams)
            .setResponsiveContentInsetEnabled(true)
            .setPrimaryLabelTextContent(headerText)
            .setContent(content)
            .setPrimaryChipContent(primaryChip)
            .build()

        val timeline = TimelineBuilders.Timeline.Builder()
            .addTimelineEntry(
                TimelineBuilders.TimelineEntry.Builder()
                    .setLayout(LayoutElementBuilders.Layout.Builder().setRoot(layout).build())
                    .build()
            )
            .build()

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setTileTimeline(timeline)
            .build()

        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(
            ResourceBuilders.Resources.Builder()
                .setVersion(RESOURCES_VERSION)
                .build()
        )

    private fun launchClickable(dest: String, id: String): ModifiersBuilders.Clickable {
        val activity = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(MainActivity::class.java.name)
            .addKeyToExtraMapping(
                LaunchNavigationBus.EXTRA_DEST,
                ActionBuilders.AndroidStringExtra.Builder().setValue(dest).build()
            )
            .build()
        val action = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(activity)
            .build()
        return ModifiersBuilders.Clickable.Builder()
            .setId(id)
            .setOnClick(action)
            .build()
    }
}

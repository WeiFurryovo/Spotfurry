package com.weifurry.spotfurry.audio

import android.content.Context
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.lang.ref.WeakReference

/** Observe the local player's actual route. Media3 still constructs and owns the AudioTrack. */
@OptIn(UnstableApi::class)
internal class TrialRenderers(
    context: Context,
    private val handler: Handler,
    private val onOutput: (Int) -> Unit
) : DefaultRenderersFactory(context) {
    @Volatile private var latest: WeakReference<AudioTrack>? = null
    private var observed: AudioTrack? = null
    private val listener = AudioRouting.OnRoutingChangedListener { source ->
        if (source === observed) sampleOutput()
    }

    @Suppress("DEPRECATION") // Media3 1.11.2 exposes the constructed AudioTrack through this hook.
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enablePlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enablePlaybackParams)
            .setAudioTrackProvider { config, attributes, sessionId, trackContext ->
                DefaultAudioSink.AudioTrackProvider.DEFAULT
                    .getAudioTrack(config, attributes, sessionId, trackContext)
                    .also { latest = WeakReference(it) }
            }
            .build()

    fun playbackHead(): Long? {
        val track = latest?.get() ?: return null
        return runCatching {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) null
            else track.playbackHeadPosition.toLong() and 0xffffffffL
        }.getOrNull()
    }

    fun sampleOutput() {
        val track = latest?.get() ?: return
        // The playback thread may already be releasing the track while we're switching items.
        val type = runCatching {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) return
            if (observed !== track) {
                detach()
                track.addOnRoutingChangedListener(listener, handler)
                observed = track
            }
            track.routedDevice?.type
        }.getOrNull() ?: return
        onOutput(type)
    }

    fun detach() {
        val track = observed ?: return
        observed = null
        runCatching { track.removeOnRoutingChangedListener(listener) }
    }
}

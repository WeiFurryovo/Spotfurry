package com.weifurry.spotfurry.playplay

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Preferred Ogg Vorbis bitrate tier for PlayPlay v5 playback. */
internal enum class PlayPlayQuality(
    val key: String,
    val label: String,
    val subtitle: String,
    val formatOrder: LongArray
) {
    LOW_96(
        key = "low_96",
        label = "省流 96 kbps",
        subtitle = "弱网 / 蓝牙网络更稳、更省电",
        formatOrder = longArrayOf(0L, 1L, 2L)
    ),
    NORMAL_160(
        key = "normal_160",
        label = "标准 160 kbps",
        subtitle = "音质与流量均衡（默认）",
        formatOrder = longArrayOf(1L, 2L, 0L)
    ),
    HIGH_320(
        key = "high_320",
        label = "高音质 320 kbps",
        subtitle = "需要 Premium，流量占用较高",
        formatOrder = longArrayOf(2L, 1L, 0L)
    );

    fun next(): PlayPlayQuality = when (this) {
        NORMAL_160 -> HIGH_320
        HIGH_320 -> LOW_96
        LOW_96 -> NORMAL_160
    }

    companion object {
        fun fromKey(raw: String?): PlayPlayQuality =
            entries.firstOrNull { it.key == raw } ?: NORMAL_160
    }
}

/**
 * Loudness metadata embedded in Spotify's `0xA7` private Ogg header at byte offset 144:
 * four little-endian float32 values (`track_gain_db`, `track_peak`, `album_gain_db`, `album_peak`).
 * Matches Flutify `audio_normalization.rs` / librespot `NormalisationData`.
 */
internal data class PlayPlayNormalization(
    val trackGainDb: Float,
    val trackPeak: Float
) {
    /**
     * Player volume multiplier in `[0.0, 1.0]`: `10^(gain_db / 20)`, peak-limited so
     * `gain * peak <= 1.0`. Only attenuates loud tracks; never clips or boosts above 1.0.
     */
    fun volumeFactor(): Float {
        var gain = 10.0.pow(trackGainDb.toDouble() / 20.0)
        if (trackPeak > 0f && gain * trackPeak.toDouble() > 1.0) {
            gain = 1.0 / trackPeak.toDouble()
        }
        return gain.toFloat().coerceIn(0f, 1f)
    }

    companion object {
        const val HEADER_OFFSET = 144
        const val BYTE_LENGTH = 16

        fun parse(bytes: ByteArray, offset: Int = 0): PlayPlayNormalization? {
            if (offset < 0 || bytes.size - offset < BYTE_LENGTH) return null
            val bb = ByteBuffer.wrap(bytes, offset, BYTE_LENGTH).order(ByteOrder.LITTLE_ENDIAN)
            val gain = bb.getFloat(offset)
            val peak = bb.getFloat(offset + 4)
            if (!gain.isFinite() || !peak.isFinite() || abs(gain) > 40f || peak <= 0f || peak > 10f) {
                return null
            }
            return PlayPlayNormalization(trackGainDb = gain, trackPeak = peak)
        }
    }
}

/** Process-wide persisted PlayPlay playback preferences (quality + ReplayGain normalization). */
internal object PlayPlayPreferences {
    private const val PREFS_NAME = "spotfurry_playplay_prefs"
    private const val KEY_QUALITY = "audio_quality"
    private const val KEY_NORMALIZATION = "replay_gain_enabled"

    private val qualityState = MutableStateFlow(PlayPlayQuality.NORMAL_160)
    private val normalizationState = MutableStateFlow(true)
    private val volumeListeners = LinkedHashSet<() -> Unit>()
    private var initialized = false

    val qualityFlow: StateFlow<PlayPlayQuality> = qualityState.asStateFlow()
    val normalizationFlow: StateFlow<Boolean> = normalizationState.asStateFlow()

    fun currentQuality(): PlayPlayQuality = qualityState.value
    fun isNormalizationEnabled(): Boolean = normalizationState.value

    @Synchronized
    fun addVolumeListener(listener: () -> Unit) {
        volumeListeners += listener
    }

    @Synchronized
    fun removeVolumeListener(listener: () -> Unit) {
        volumeListeners -= listener
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun sync(context: Context) {
        if (initialized) return
        val p = prefs(context)
        qualityState.value = PlayPlayQuality.fromKey(p.getString(KEY_QUALITY, null))
        normalizationState.value = p.getBoolean(KEY_NORMALIZATION, true)
        initialized = true
    }

    @Synchronized
    fun setQuality(context: Context, quality: PlayPlayQuality) {
        prefs(context).edit().putString(KEY_QUALITY, quality.key).apply()
        initialized = true
        qualityState.value = quality
    }

    fun setNormalizationEnabled(context: Context, enabled: Boolean) {
        val snapshot: List<() -> Unit>
        synchronized(this) {
            prefs(context).edit().putBoolean(KEY_NORMALIZATION, enabled).apply()
            initialized = true
            normalizationState.value = enabled
            snapshot = volumeListeners.toList()
        }
        for (listener in snapshot) listener()
    }
}

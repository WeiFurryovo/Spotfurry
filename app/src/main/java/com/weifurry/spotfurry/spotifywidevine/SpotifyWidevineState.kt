package com.weifurry.spotfurry.spotifywidevine

internal data class WidevineTrackItem(
    val uri: String,
    val title: String,
    val artist: String
)

internal enum class WidevinePlaybackPhase(val label: String) {
    IDLE("待机"),
    RESOLVING("解析曲目"),
    BUFFERING("解密缓冲中"),
    PLAYING("播放中"),
    PAUSED("已暂停"),
    ENDED("已播完"),
    ERROR("异常")
}

internal data class WidevinePlaybackSnapshot(
    val paired: Boolean = false,
    val widevineSupported: Boolean = false,
    val phase: WidevinePlaybackPhase = WidevinePlaybackPhase.IDLE,
    val trackUri: String = "",
    val title: String = "",
    val artist: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val detail: String = "",
    val queueIndex: Int = -1,
    val queueSize: Int = 0
) {
    val hasTrack: Boolean get() = trackUri.isNotBlank()
    val active: Boolean
        get() =
            phase == WidevinePlaybackPhase.RESOLVING ||
                phase == WidevinePlaybackPhase.BUFFERING ||
                phase == WidevinePlaybackPhase.PLAYING ||
                phase == WidevinePlaybackPhase.PAUSED
    val hasNext: Boolean get() = queueSize > 0 && queueIndex in 0 until (queueSize - 1)
    val hasPrevious: Boolean get() = queueSize > 0 && queueIndex > 0
}

internal interface WidevinePlaybackBackend {
    fun hasSafeOutput(): Boolean
    fun hasStoredCredentials(): Boolean
    fun hasWidevineCdm(): Boolean
    fun startTrack(item: WidevineTrackItem, generation: Int)
    fun pausePlayer()
    fun resumePlayer(): Boolean
    fun stopAndRelease()
    fun currentPositionMs(): Long
    fun durationMs(): Long
}

/**
 * Pure-Kotlin state machine for Spotify Widevine (Media3 ExoPlayer + FrameworkMediaDrm)
 * playback on Wear OS. Enforces headphone-only output, stale generation filtering,
 * and explicit Widevine CDM reporting so devices lacking Widevine never play silent time.
 */
internal class SpotifyWidevineStateMachine(
    private val backend: WidevinePlaybackBackend,
    private val onStateChanged: (WidevinePlaybackSnapshot) -> Unit
) {
    private var queue: List<WidevineTrackItem> = emptyList()
    private var queueIndex: Int = -1
    private var generation: Int = 0

    var snapshot: WidevinePlaybackSnapshot =
        WidevinePlaybackSnapshot(
            paired = backend.hasStoredCredentials(),
            widevineSupported = backend.hasWidevineCdm()
        )
        private set

    fun refreshState(): WidevinePlaybackSnapshot {
        val paired = backend.hasStoredCredentials()
        val wv = backend.hasWidevineCdm()
        val pos = if (snapshot.active) backend.currentPositionMs() else snapshot.positionMs
        val dur =
            if (snapshot.active) {
                backend.durationMs().takeIf { it > 0L } ?: snapshot.durationMs
            } else {
                snapshot.durationMs
            }
        return emit(
            snapshot.copy(
                paired = paired,
                widevineSupported = wv,
                positionMs = pos,
                durationMs = dur
            )
        )
    }

    fun onPairingSucceeded(detail: String = "已完成 sp_dc 导入与令牌校验，可从 Spotify 音乐库选歌播放"): WidevinePlaybackSnapshot =
        emit(
            snapshot.copy(
                paired = true,
                widevineSupported = backend.hasWidevineCdm(),
                detail = detail
            )
        )

    fun onPairingFailed(message: String): WidevinePlaybackSnapshot =
        emit(
            snapshot.copy(
                paired = backend.hasStoredCredentials(),
                widevineSupported = backend.hasWidevineCdm(),
                phase = WidevinePlaybackPhase.ERROR,
                detail = message
            )
        )

    fun playQueue(items: List<WidevineTrackItem>, startIndex: Int): WidevinePlaybackSnapshot {
        val valid = items.filter { it.uri.isNotBlank() }
        if (valid.isEmpty()) {
            return emit(
                snapshot.copy(
                    phase = WidevinePlaybackPhase.ERROR,
                    detail = "队列为空，未选择可播放曲目"
                )
            )
        }
        queue = valid
        queueIndex = startIndex.coerceIn(0, valid.lastIndex)
        return startCurrentTrack()
    }

    fun replayCurrent(): WidevinePlaybackSnapshot {
        if (queueIndex !in queue.indices) return snapshot
        return startCurrentTrack()
    }

    fun pause(): WidevinePlaybackSnapshot {
        if (!snapshot.active) return snapshot
        backend.pausePlayer()
        val pos = backend.currentPositionMs().takeIf { it > 0L } ?: snapshot.positionMs
        return emit(
            snapshot.copy(
                phase = WidevinePlaybackPhase.PAUSED,
                positionMs = pos,
                detail = "已暂停（Widevine）"
            )
        )
    }

    fun resume(): WidevinePlaybackSnapshot {
        if (snapshot.phase != WidevinePlaybackPhase.PAUSED) return snapshot
        if (!backend.hasSafeOutput()) {
            return emit(
                snapshot.copy(
                    phase = WidevinePlaybackPhase.PAUSED,
                    detail = HEADPHONES_ONLY_BLOCKED_MESSAGE
                )
            )
        }
        if (!backend.hasWidevineCdm()) {
            return emit(
                snapshot.copy(
                    phase = WidevinePlaybackPhase.ERROR,
                    detail = WIDEVINE_MISSING_MESSAGE
                )
            )
        }
        if (!backend.resumePlayer()) {
            return emit(
                snapshot.copy(
                    phase = WidevinePlaybackPhase.PAUSED,
                    detail = "无法恢复播放，请检查音频焦点或蓝牙耳机连接"
                )
            )
        }
        return emit(
            snapshot.copy(
                phase = WidevinePlaybackPhase.PLAYING,
                detail = "正在使用系统 Widevine 独立播放"
            )
        )
    }

    fun skipNext(): WidevinePlaybackSnapshot {
        if (queueIndex + 1 !in queue.indices) return snapshot
        queueIndex += 1
        return startCurrentTrack()
    }

    fun skipPrevious(): WidevinePlaybackSnapshot {
        if (queueIndex - 1 !in queue.indices) return snapshot
        queueIndex -= 1
        return startCurrentTrack()
    }

    fun stop(): WidevinePlaybackSnapshot {
        generation += 1
        backend.stopAndRelease()
        return emit(
            snapshot.copy(
                paired = backend.hasStoredCredentials(),
                widevineSupported = backend.hasWidevineCdm(),
                phase = WidevinePlaybackPhase.IDLE,
                positionMs = 0L,
                detail = "已停止 Widevine 播放"
            )
        )
    }

    fun clearCredentials(): WidevinePlaybackSnapshot {
        generation += 1
        queue = emptyList()
        queueIndex = -1
        backend.stopAndRelease()
        return emit(
            WidevinePlaybackSnapshot(
                paired = false,
                widevineSupported = backend.hasWidevineCdm(),
                phase = WidevinePlaybackPhase.IDLE,
                detail = "已清除 Widevine 网页凭证"
            )
        )
    }

    fun onOutputDisconnected(): WidevinePlaybackSnapshot {
        if (!snapshot.active) return snapshot
        backend.pausePlayer()
        val pos = backend.currentPositionMs().takeIf { it > 0L } ?: snapshot.positionMs
        return emit(
            snapshot.copy(
                phase = WidevinePlaybackPhase.PAUSED,
                positionMs = pos,
                detail = "蓝牙耳机已断开，已自动暂停防外放"
            )
        )
    }

    fun onTrackResolved(
        gen: Int,
        durationMs: Long,
        streamSummary: String
    ): WidevinePlaybackSnapshot {
        if (gen != generation) return snapshot
        val updatedDuration = durationMs.takeIf { it > 0L } ?: snapshot.durationMs
        if (!backend.hasWidevineCdm()) {
            return emit(
                snapshot.copy(
                    widevineSupported = false,
                    phase = WidevinePlaybackPhase.ERROR,
                    durationMs = updatedDuration,
                    detail = "协议取流成功（$streamSummary），但$WIDEVINE_MISSING_MESSAGE"
                )
            )
        }
        return emit(
            snapshot.copy(
                widevineSupported = true,
                phase = WidevinePlaybackPhase.BUFFERING,
                durationMs = updatedDuration,
                detail = "已获取加密清单（$streamSummary），正在请求 Widevine 授权…"
            )
        )
    }

    fun onTrackResolveFailed(gen: Int, message: String, sessionExpired: Boolean = false): WidevinePlaybackSnapshot {
        if (gen != generation) return snapshot
        return emit(
            snapshot.copy(
                paired = if (sessionExpired) false else backend.hasStoredCredentials(),
                phase = WidevinePlaybackPhase.ERROR,
                detail = message
            )
        )
    }

    fun onPlayerPlaying(gen: Int, positionMs: Long, durationMs: Long): WidevinePlaybackSnapshot {
        if (gen != generation) return snapshot
        return emit(
            snapshot.copy(
                phase = WidevinePlaybackPhase.PLAYING,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.takeIf { it > 0L } ?: snapshot.durationMs,
                detail = "正在使用系统 Widevine 独立播放"
            )
        )
    }

    fun onPlayerBuffering(gen: Int, positionMs: Long): WidevinePlaybackSnapshot {
        if (gen != generation) return snapshot
        if (snapshot.phase == WidevinePlaybackPhase.PAUSED || snapshot.phase == WidevinePlaybackPhase.IDLE) {
            return snapshot
        }
        return emit(
            snapshot.copy(
                phase = WidevinePlaybackPhase.BUFFERING,
                positionMs = positionMs.coerceAtLeast(0L)
            )
        )
    }

    fun onPlayerPausedBySystem(gen: Int, positionMs: Long): WidevinePlaybackSnapshot {
        if (gen != generation) return snapshot
        if (!snapshot.active) return snapshot
        return emit(
            snapshot.copy(
                phase = WidevinePlaybackPhase.PAUSED,
                positionMs = positionMs.coerceAtLeast(0L),
                detail = "已暂停（系统音频焦点或设备变化）"
            )
        )
    }

    fun onPlayerEnded(gen: Int): WidevinePlaybackSnapshot {
        if (gen != generation) return snapshot
        if (queueIndex + 1 in queue.indices) {
            queueIndex += 1
            return startCurrentTrack()
        }
        return emit(
            snapshot.copy(
                phase = WidevinePlaybackPhase.ENDED,
                positionMs = snapshot.durationMs,
                detail = "当前队列已播完"
            )
        )
    }

    fun onPlayerError(gen: Int, message: String, sessionExpired: Boolean = false): WidevinePlaybackSnapshot {
        if (gen != generation) return snapshot
        return emit(
            snapshot.copy(
                paired = if (sessionExpired) false else backend.hasStoredCredentials(),
                phase = WidevinePlaybackPhase.ERROR,
                detail = message
            )
        )
    }

    private fun startCurrentTrack(): WidevinePlaybackSnapshot {
        val item = queue[queueIndex]
        if (!backend.hasStoredCredentials()) {
            return emit(
                snapshot.copy(
                    paired = false,
                    phase = WidevinePlaybackPhase.ERROR,
                    trackUri = item.uri,
                    title = item.title,
                    artist = item.artist,
                    queueIndex = queueIndex,
                    queueSize = queue.size,
                    detail = "尚未导入 open.spotify.com 的 sp_dc，请先扫码配对"
                )
            )
        }
        if (!backend.hasSafeOutput()) {
            return emit(
                snapshot.copy(
                    paired = true,
                    phase = WidevinePlaybackPhase.PAUSED,
                    trackUri = item.uri,
                    title = item.title,
                    artist = item.artist,
                    positionMs = 0L,
                    durationMs = 0L,
                    queueIndex = queueIndex,
                    queueSize = queue.size,
                    detail = HEADPHONES_ONLY_BLOCKED_MESSAGE
                )
            )
        }
        generation += 1
        val currentGen = generation
        val updated =
            emit(
                WidevinePlaybackSnapshot(
                    paired = true,
                    widevineSupported = backend.hasWidevineCdm(),
                    phase = WidevinePlaybackPhase.RESOLVING,
                    trackUri = item.uri,
                    title = item.title,
                    artist = item.artist,
                    positionMs = 0L,
                    durationMs = 0L,
                    detail = "正在解析 Spotify 曲目清单与 CDN 地址…",
                    queueIndex = queueIndex,
                    queueSize = queue.size
                )
            )
        backend.startTrack(item, currentGen)
        return updated
    }

    private fun emit(next: WidevinePlaybackSnapshot): WidevinePlaybackSnapshot {
        snapshot = next
        onStateChanged(next)
        return next
    }

    companion object {
        const val WIDEVINE_MISSING_MESSAGE =
            "当前设备缺少系统 Widevine CDM，无法在本地解密播放（可在带 Widevine 的手表/手机/模拟器上播放）"
        private const val HEADPHONES_ONLY_BLOCKED_MESSAGE =
            "已开启仅蓝牙耳机模式，请连接耳机或在「实验与工具」关闭"
    }
}

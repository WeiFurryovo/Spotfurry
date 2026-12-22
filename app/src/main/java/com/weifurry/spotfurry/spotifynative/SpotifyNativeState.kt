package com.weifurry.spotfurry.spotifynative

import kotlinx.serialization.Serializable

internal enum class NativePlaybackPhase(val label: String) {
    UNPAIRED("未配对本机播放"),
    IDLE("本机播放就绪"),
    CONNECTING("连接 Spotify 中"),
    LOADING("加载曲目中"),
    PLAYING("手表本机播放中"),
    PAUSED("已暂停"),
    ENDED("队列已播完"),
    STOPPED("已停止"),
    HEADPHONES("请连接耳机后再试"),
    FAILED("本机播放失败")
}

@Serializable
internal data class NativeTrackItem(
    val uri: String,
    val title: String,
    val artist: String,
    val durationMs: Long = 0L
)

internal data class NativePlaybackSnapshot(
    val phase: NativePlaybackPhase = NativePlaybackPhase.UNPAIRED,
    val paired: Boolean = false,
    val trackUri: String = "",
    val title: String = "",
    val artist: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    val detail: String = ""
) {
    val active: Boolean
        get() =
            phase == NativePlaybackPhase.CONNECTING ||
                phase == NativePlaybackPhase.LOADING ||
                phase == NativePlaybackPhase.PLAYING ||
                phase == NativePlaybackPhase.PAUSED

    val holdsWakeLock: Boolean
        get() =
            phase == NativePlaybackPhase.CONNECTING ||
                phase == NativePlaybackPhase.LOADING ||
                phase == NativePlaybackPhase.PLAYING

    val hasTrack: Boolean get() = trackUri.isNotBlank() && title.isNotBlank()
    val hasNext: Boolean get() = queueSize > 0 && queueIndex in 0 until (queueSize - 1)
    val hasPrevious: Boolean get() = queueSize > 0 && queueIndex > 0

    companion object {
        fun sample(
            phase: NativePlaybackPhase,
            paired: Boolean,
            trackUri: String = "",
            title: String = "",
            artist: String = "",
            positionMs: Long = 0L,
            durationMs: Long = 0L,
            queueIndex: Int = -1,
            queueSize: Int = 0,
            detail: String = ""
        ): NativePlaybackSnapshot {
            val safeDuration = durationMs.coerceAtLeast(0L)
            val safePosition =
                positionMs.coerceAtLeast(0L).let { pos ->
                    if (safeDuration == 0L) pos else minOf(pos, safeDuration)
                }
            val safeSize = queueSize.coerceAtLeast(0)
            val safeIndex = if (safeSize == 0) -1 else queueIndex.coerceIn(0, safeSize - 1)
            return NativePlaybackSnapshot(
                phase = phase,
                paired = paired,
                trackUri = trackUri,
                title = title,
                artist = artist,
                positionMs = safePosition,
                durationMs = safeDuration,
                queueIndex = safeIndex,
                queueSize = safeSize,
                detail = detail
            )
        }
    }
}

internal interface NativePlaybackBackend {
    fun hasSafeOutput(): Boolean
    fun hasStoredCredentials(): Boolean
    fun isNativeLibraryAvailable(): Boolean
    fun startTrack(item: NativeTrackItem, generation: Int)
    fun pauseNative()
    fun resumeNative(): Boolean
    fun stopAndRelease(disconnectSession: Boolean)
}

/**
 * Pure-Kotlin state machine for native librespot playback on Wear OS.
 * Keeps queue navigation, headphone enforcement, audio focus handling, and
 * stale-event rejection deterministic and JVM-testable.
 */
internal class SpotifyNativeStateMachine(
    private val backend: NativePlaybackBackend,
    private val onSnapshotChanged: (NativePlaybackSnapshot) -> Unit = {}
) {
    private var queue: List<NativeTrackItem> = emptyList()
    private var queueIndex: Int = -1
    private var generation: Int = 0

    var snapshot: NativePlaybackSnapshot =
        if (backend.hasStoredCredentials()) {
            NativePlaybackSnapshot(phase = NativePlaybackPhase.IDLE, paired = true)
        } else {
            NativePlaybackSnapshot(phase = NativePlaybackPhase.UNPAIRED, paired = false)
        }
        private set

    fun refreshPairingState(): NativePlaybackSnapshot {
        val paired = backend.hasStoredCredentials()
        if (paired == snapshot.paired) return snapshot
        val nextPhase =
            when {
                !paired -> NativePlaybackPhase.UNPAIRED
                snapshot.phase == NativePlaybackPhase.UNPAIRED -> NativePlaybackPhase.IDLE
                else -> snapshot.phase
            }
        return update(snapshot.copy(phase = nextPhase, paired = paired, detail = ""))
    }

    fun onPairingSucceeded(): NativePlaybackSnapshot {
        val nextPhase =
            if (snapshot.phase == NativePlaybackPhase.UNPAIRED || snapshot.phase == NativePlaybackPhase.FAILED) {
                NativePlaybackPhase.IDLE
            } else {
                snapshot.phase
            }
        return update(
            snapshot.copy(
                phase = nextPhase,
                paired = true,
                detail = "本机播放已配对，可在 Spotify 音乐库中点歌"
            )
        )
    }

    fun onPairingFailed(message: String): NativePlaybackSnapshot {
        val paired = backend.hasStoredCredentials()
        return update(
            NativePlaybackSnapshot.sample(
                phase = if (paired) NativePlaybackPhase.FAILED else NativePlaybackPhase.UNPAIRED,
                paired = paired,
                detail = message.ifBlank { "本机配对失败" }
            )
        )
    }

    fun playQueue(items: List<NativeTrackItem>, startIndex: Int = 0): NativePlaybackSnapshot {
        val valid = items.filter { isPlayableSpotifyTrackUri(it.uri) }
        if (valid.isEmpty()) {
            return update(
                snapshot.copy(
                    phase = NativePlaybackPhase.FAILED,
                    detail = "缺少可播放的 Spotify 曲目 URI"
                )
            )
        }

        queue = valid
        queueIndex = startIndex.coerceIn(valid.indices)
        val current = queue[queueIndex]

        if (!backend.isNativeLibraryAvailable()) {
            return failTrack(current, "当前安装包缺少 32/64 位本机音频内核")
        }
        if (!backend.hasStoredCredentials()) {
            return update(
                NativePlaybackSnapshot.sample(
                    phase = NativePlaybackPhase.UNPAIRED,
                    paired = false,
                    trackUri = current.uri,
                    title = current.title,
                    artist = current.artist,
                    durationMs = current.durationMs,
                    queueIndex = queueIndex,
                    queueSize = queue.size,
                    detail = "请先完成手表本机 Spotify 配对"
                )
            )
        }
        if (!backend.hasSafeOutput()) {
            generation += 1
            backend.stopAndRelease(disconnectSession = false)
            return update(
                NativePlaybackSnapshot.sample(
                    phase = NativePlaybackPhase.HEADPHONES,
                    paired = true,
                    trackUri = current.uri,
                    title = current.title,
                    artist = current.artist,
                    durationMs = current.durationMs,
                    queueIndex = queueIndex,
                    queueSize = queue.size,
                    detail = "未检测到耳机输出，已阻止扬声器外放"
                )
            )
        }

        return beginTrack(current)
    }

    fun replayCurrent(): NativePlaybackSnapshot {
        val current = currentTrackOrNull() ?: return snapshot
        return playQueue(queue, queueIndex)
    }

    fun pause(): NativePlaybackSnapshot {
        if (snapshot.phase != NativePlaybackPhase.PLAYING &&
            snapshot.phase != NativePlaybackPhase.LOADING &&
            snapshot.phase != NativePlaybackPhase.CONNECTING
        ) {
            return snapshot
        }
        backend.pauseNative()
        return update(snapshot.copy(phase = NativePlaybackPhase.PAUSED, detail = ""))
    }

    fun resume(): NativePlaybackSnapshot {
        if (snapshot.phase != NativePlaybackPhase.PAUSED) {
            return snapshot
        }
        if (!backend.hasSafeOutput()) {
            return onOutputDisconnected()
        }
        val resumed = backend.resumeNative()
        return if (resumed) {
            update(snapshot.copy(phase = NativePlaybackPhase.PLAYING, detail = ""))
        } else {
            update(snapshot.copy(phase = NativePlaybackPhase.PAUSED, detail = "无法获取音频焦点"))
        }
    }

    fun skipNext(): NativePlaybackSnapshot {
        if (!snapshot.hasNext) return snapshot
        return playQueue(queue, queueIndex + 1)
    }

    fun skipPrevious(): NativePlaybackSnapshot {
        if (!snapshot.hasPrevious) return snapshot
        return playQueue(queue, queueIndex - 1)
    }

    fun stop(): NativePlaybackSnapshot {
        if (!snapshot.active) return snapshot
        generation += 1
        backend.stopAndRelease(disconnectSession = false)
        return update(
            snapshot.copy(
                phase = NativePlaybackPhase.STOPPED,
                positionMs = 0L,
                detail = ""
            )
        )
    }

    fun clearCredentials(): NativePlaybackSnapshot {
        generation += 1
        queue = emptyList()
        queueIndex = -1
        backend.stopAndRelease(disconnectSession = true)
        return update(
            NativePlaybackSnapshot(
                phase = NativePlaybackPhase.UNPAIRED,
                paired = false,
                detail = "已清除手表本机 Spotify 凭证"
            )
        )
    }

    fun onOutputDisconnected(): NativePlaybackSnapshot {
        if (!snapshot.active) return snapshot
        generation += 1
        backend.stopAndRelease(disconnectSession = false)
        return update(
            snapshot.copy(
                phase = NativePlaybackPhase.HEADPHONES,
                positionMs = 0L,
                detail = "耳机已断开，已停止播放避免外放"
            )
        )
    }

    fun onAudioFocusLost(): NativePlaybackSnapshot {
        if (snapshot.phase != NativePlaybackPhase.PLAYING &&
            snapshot.phase != NativePlaybackPhase.LOADING &&
            snapshot.phase != NativePlaybackPhase.CONNECTING
        ) {
            return snapshot
        }
        backend.pauseNative()
        return update(
            snapshot.copy(
                phase = NativePlaybackPhase.PAUSED,
                detail = "已因音频焦点变化暂停"
            )
        )
    }

    fun onBackendConnectFailed(generationToken: Int, message: String): NativePlaybackSnapshot {
        if (generationToken != generation || !snapshot.active) return snapshot
        generation += 1
        backend.stopAndRelease(disconnectSession = false)
        return update(
            snapshot.copy(
                phase = NativePlaybackPhase.FAILED,
                positionMs = 0L,
                detail = message.ifBlank { "连接 Spotify 失败" }
            )
        )
    }

    fun onBackendTrackLoaded(generationToken: Int): NativePlaybackSnapshot {
        if (generationToken != generation || snapshot.phase != NativePlaybackPhase.CONNECTING) {
            return snapshot
        }
        return update(snapshot.copy(phase = NativePlaybackPhase.LOADING, detail = ""))
    }

    fun onNativeEvent(
        kind: String,
        trackUri: String,
        title: String,
        artist: String,
        positionMs: Long,
        durationMs: Long,
        detail: String
    ): NativePlaybackSnapshot {
        if (!snapshot.active && kind != "DISCONNECTED") {
            return snapshot
        }
        if (trackUri.isNotBlank() &&
            snapshot.trackUri.isNotBlank() &&
            trackUri != snapshot.trackUri &&
            kind != "DISCONNECTED"
        ) {
            // Ignore late events from a previously skipped or stopped track.
            return snapshot
        }

        return when (kind) {
            "LOADING" -> {
                if (snapshot.phase == NativePlaybackPhase.PAUSED) {
                    snapshot
                } else {
                    update(
                        NativePlaybackSnapshot.sample(
                            phase = NativePlaybackPhase.LOADING,
                            paired = snapshot.paired,
                            trackUri = snapshot.trackUri,
                            title = snapshot.title,
                            artist = snapshot.artist,
                            positionMs = positionMs,
                            durationMs = snapshot.durationMs,
                            queueIndex = queueIndex,
                            queueSize = queue.size
                        )
                    )
                }
            }
            "TRACK" -> {
                val resolvedTitle = title.ifBlank { snapshot.title }
                val resolvedArtist = artist.ifBlank { snapshot.artist }
                val resolvedDuration = if (durationMs > 0L) durationMs else snapshot.durationMs
                update(
                    NativePlaybackSnapshot.sample(
                        phase = snapshot.phase,
                        paired = snapshot.paired,
                        trackUri = snapshot.trackUri.ifBlank { trackUri },
                        title = resolvedTitle,
                        artist = resolvedArtist,
                        positionMs = snapshot.positionMs,
                        durationMs = resolvedDuration,
                        queueIndex = queueIndex,
                        queueSize = queue.size,
                        detail = snapshot.detail
                    )
                )
            }
            "PLAYING" -> {
                if (snapshot.phase == NativePlaybackPhase.PAUSED) {
                    // Never allow a stale playing callback to override an explicit pause.
                    snapshot
                } else if (!backend.hasSafeOutput()) {
                    onOutputDisconnected()
                } else {
                    update(
                        NativePlaybackSnapshot.sample(
                            phase = NativePlaybackPhase.PLAYING,
                            paired = snapshot.paired,
                            trackUri = snapshot.trackUri,
                            title = snapshot.title,
                            artist = snapshot.artist,
                            positionMs = positionMs,
                            durationMs = snapshot.durationMs,
                            queueIndex = queueIndex,
                            queueSize = queue.size
                        )
                    )
                }
            }
            "PAUSED" -> {
                update(
                    NativePlaybackSnapshot.sample(
                        phase = NativePlaybackPhase.PAUSED,
                        paired = snapshot.paired,
                        trackUri = snapshot.trackUri,
                        title = snapshot.title,
                        artist = snapshot.artist,
                        positionMs = positionMs,
                        durationMs = snapshot.durationMs,
                        queueIndex = queueIndex,
                        queueSize = queue.size,
                        detail = snapshot.detail
                    )
                )
            }
            "POSITION" -> {
                if (snapshot.phase != NativePlaybackPhase.PLAYING) {
                    snapshot
                } else {
                    val sampled =
                        NativePlaybackSnapshot.sample(
                            phase = NativePlaybackPhase.PLAYING,
                            paired = snapshot.paired,
                            trackUri = snapshot.trackUri,
                            title = snapshot.title,
                            artist = snapshot.artist,
                            positionMs = positionMs,
                            durationMs = snapshot.durationMs,
                            queueIndex = queueIndex,
                            queueSize = queue.size
                        )
                    if (sampled == snapshot) snapshot else update(sampled)
                }
            }
            "ENDED" -> handleTrackEnded()
            "STOPPED" -> {
                if (!snapshot.active) snapshot else stop()
            }
            "UNAVAILABLE" -> {
                generation += 1
                backend.stopAndRelease(disconnectSession = false)
                update(
                    snapshot.copy(
                        phase = NativePlaybackPhase.FAILED,
                        positionMs = 0L,
                        detail = detail.ifBlank { "当前曲目暂不可播放（需要 Premium 账号）" }
                    )
                )
            }
            "DISCONNECTED" -> {
                if (!snapshot.active) {
                    snapshot
                } else {
                    generation += 1
                    backend.stopAndRelease(disconnectSession = false)
                    update(
                        snapshot.copy(
                            phase = NativePlaybackPhase.FAILED,
                            positionMs = 0L,
                            detail = detail.ifBlank { "Spotify 连接已断开，请重试" }
                        )
                    )
                }
            }
            else -> snapshot
        }
    }

    private fun handleTrackEnded(): NativePlaybackSnapshot {
        if (snapshot.hasNext) {
            return if (backend.hasSafeOutput()) {
                playQueue(queue, queueIndex + 1)
            } else {
                onOutputDisconnected()
            }
        }
        generation += 1
        backend.stopAndRelease(disconnectSession = false)
        return update(
            NativePlaybackSnapshot.sample(
                phase = NativePlaybackPhase.ENDED,
                paired = snapshot.paired,
                trackUri = snapshot.trackUri,
                title = snapshot.title,
                artist = snapshot.artist,
                positionMs = snapshot.durationMs,
                durationMs = snapshot.durationMs,
                queueIndex = queueIndex,
                queueSize = queue.size,
                detail = "本机播放队列已结束"
            )
        )
    }

    private fun beginTrack(item: NativeTrackItem): NativePlaybackSnapshot {
        generation += 1
        val token = generation
        val next =
            update(
                NativePlaybackSnapshot.sample(
                    phase = NativePlaybackPhase.CONNECTING,
                    paired = true,
                    trackUri = item.uri,
                    title = item.title,
                    artist = item.artist,
                    positionMs = 0L,
                    durationMs = item.durationMs,
                    queueIndex = queueIndex,
                    queueSize = queue.size
                )
            )
        backend.startTrack(item, token)
        return next
    }

    private fun failTrack(item: NativeTrackItem, detail: String): NativePlaybackSnapshot =
        update(
            NativePlaybackSnapshot.sample(
                phase = NativePlaybackPhase.FAILED,
                paired = backend.hasStoredCredentials(),
                trackUri = item.uri,
                title = item.title,
                artist = item.artist,
                durationMs = item.durationMs,
                queueIndex = queueIndex,
                queueSize = queue.size,
                detail = detail
            )
        )

    private fun currentTrackOrNull(): NativeTrackItem? =
        queue.getOrNull(queueIndex)

    private fun update(next: NativePlaybackSnapshot): NativePlaybackSnapshot {
        snapshot = next
        onSnapshotChanged(next)
        return next
    }
}

internal fun isPlayableSpotifyTrackUri(uri: String): Boolean =
    SPOTIFY_TRACK_URI_REGEX.matches(uri.trim())

private val SPOTIFY_TRACK_URI_REGEX = Regex("^spotify:(track|episode):[A-Za-z0-9]{22}$")

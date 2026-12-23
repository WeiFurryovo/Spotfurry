package com.weifurry.spotfurry.spotifysoloist

internal data class SoloistTrackItem(
    val uri: String,
    val title: String,
    val artist: String
)

internal enum class SoloistPlaybackPhase(val label: String) {
    IDLE("待机"),
    CONNECTING("连接中"),
    BUFFERING("缓冲中"),
    PLAYING("播放中"),
    PAUSED("已暂停"),
    ENDED("已播完"),
    ERROR("异常")
}

internal data class SoloistPlaybackSnapshot(
    val paired: Boolean = false,
    val phase: SoloistPlaybackPhase = SoloistPlaybackPhase.IDLE,
    val serverUrl: String = "",
    val deviceName: String = "",
    val audioQuality: String = "",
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
            phase == SoloistPlaybackPhase.CONNECTING ||
                phase == SoloistPlaybackPhase.BUFFERING ||
                phase == SoloistPlaybackPhase.PLAYING ||
                phase == SoloistPlaybackPhase.PAUSED
    val hasNext: Boolean get() = queueSize > 0 && queueIndex in 0 until (queueSize - 1)
    val hasPrevious: Boolean get() = queueSize > 0 && queueIndex > 0
}

internal interface SoloistPlaybackBackend {
    fun hasAllowedOutput(): Boolean
    fun loadStoredConfig(): SoloistStoredConfig?
    fun startRemotePlay(item: SoloistTrackItem, queueUris: List<String>, generation: Int)
    fun pauseRemoteAndPlayer(generation: Int)
    fun resumeRemoteAndPlayer(generation: Int)
    fun stopPlayerOnly()
    fun stopRemoteAndRelease()
    fun probeRemoteStatus(generation: Int)
}

/**
 * Pure-Kotlin state machine for Spotify Soloist cloud bridge playback on Wear OS.
 *
 * Coordinates watch-side Media3 live streaming with the remote Soloist daemon:
 * - Allows the built-in watch speaker by default while respecting `AudioOutputPolicy`
 *   headphones-only mode and auto-pausing both ExoPlayer and Soloist on Bluetooth disconnect.
 * - Filters stale async callbacks by monotonic generation counter.
 * - Synchronizes remote track metadata, audio quality, position interpolation, and queue transitions.
 */
internal class SpotifySoloistStateMachine(
    private val backend: SoloistPlaybackBackend,
    private val onStateChanged: (SoloistPlaybackSnapshot) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private var queue: List<SoloistTrackItem> = emptyList()
    private var queueIndex: Int = -1
    private var generation: Int = 0
    private var observedRemotePlayingForGen: Int = -1
    private var currentTrackStartedRemotely: Boolean = false
    private var positionAnchorValueMs: Long = 0L
    private var positionAnchorTimeMs: Long = 0L
    private var playbackSpeed: Double = 0.0

    var snapshot: SoloistPlaybackSnapshot = initialSnapshot()
        private set

    private fun initialSnapshot(): SoloistPlaybackSnapshot {
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        return SoloistPlaybackSnapshot(
            paired = config != null,
            serverUrl = config?.baseUrl.orEmpty(),
            deviceName = config?.deviceName.orEmpty()
        )
    }

    fun refreshState(): SoloistPlaybackSnapshot {
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        val paired = config != null
        val serverUrl = config?.baseUrl.orEmpty()
        val deviceName =
            if (paired) {
                snapshot.deviceName.ifBlank { config.deviceName }
            } else {
                ""
            }
        val newlyPaired = paired && !snapshot.paired
        val nextPhase =
            if (newlyPaired && snapshot.phase == SoloistPlaybackPhase.ERROR) {
                SoloistPlaybackPhase.IDLE
            } else {
                snapshot.phase
            }
        val nextDetail =
            if (newlyPaired) {
                val label = deviceName.ifBlank { "云端 Soloist 服务器" }
                "已连接 $label，可去音乐库选歌或检测状态"
            } else {
                snapshot.detail
            }
        val pos =
            if (snapshot.phase == SoloistPlaybackPhase.PLAYING) {
                currentInterpolatedPositionMs()
            } else {
                snapshot.positionMs
            }
        return emit(
            snapshot.copy(
                paired = paired,
                phase = nextPhase,
                serverUrl = serverUrl,
                deviceName = deviceName,
                positionMs = pos,
                detail = nextDetail
            )
        )
    }

    fun playQueue(items: List<SoloistTrackItem>, startIndex: Int): SoloistPlaybackSnapshot {
        val valid = items.filter { it.uri.isNotBlank() }
        if (valid.isEmpty()) {
            return emit(
                snapshot.copy(
                    phase = SoloistPlaybackPhase.ERROR,
                    detail = "队列为空，未选择可播放曲目"
                )
            )
        }
        queue = valid
        queueIndex = startIndex.coerceIn(0, valid.lastIndex)
        return startCurrentTrack()
    }

    fun replayCurrent(): SoloistPlaybackSnapshot {
        if (queueIndex in queue.indices) {
            return startCurrentTrack()
        }
        if (snapshot.hasTrack) {
            return playQueue(
                items =
                    listOf(
                        SoloistTrackItem(
                            uri = snapshot.trackUri,
                            title = snapshot.title,
                            artist = snapshot.artist
                        )
                    ),
                startIndex = 0
            )
        }
        return snapshot
    }

    fun pause(): SoloistPlaybackSnapshot {
        if (!snapshot.active || snapshot.phase == SoloistPlaybackPhase.PAUSED) return snapshot
        val pausedPos = currentInterpolatedPositionMs()
        generation += 1
        observedRemotePlayingForGen = -1
        playbackSpeed = 0.0
        positionAnchorValueMs = pausedPos
        positionAnchorTimeMs = nowMs()
        backend.pauseRemoteAndPlayer(generation)
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.PAUSED,
                positionMs = pausedPos,
                detail = "已暂停（云端 Soloist）"
            )
        )
    }

    fun resume(): SoloistPlaybackSnapshot {
        if (snapshot.phase != SoloistPlaybackPhase.PAUSED) return snapshot
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        if (config == null) {
            return emit(
                snapshot.copy(
                    paired = false,
                    serverUrl = "",
                    phase = SoloistPlaybackPhase.ERROR,
                    detail = UNPAIRED_MESSAGE
                )
            )
        }
        if (!backend.hasAllowedOutput()) {
            return emit(
                snapshot.copy(
                    paired = true,
                    serverUrl = config.baseUrl,
                    phase = SoloistPlaybackPhase.PAUSED,
                    detail = HEADPHONES_ONLY_BLOCKED_MESSAGE
                )
            )
        }
        if (!currentTrackStartedRemotely && queueIndex in queue.indices) {
            return startCurrentTrack()
        }
        generation += 1
        val currentGen = generation
        observedRemotePlayingForGen = -1
        val updated =
            emit(
                snapshot.copy(
                    paired = true,
                    serverUrl = config.baseUrl,
                    phase = SoloistPlaybackPhase.CONNECTING,
                    detail = "正在恢复云端 Soloist 播放…"
                )
            )
        backend.resumeRemoteAndPlayer(currentGen)
        return updated
    }

    fun skipNext(): SoloistPlaybackSnapshot {
        if (queueIndex + 1 !in queue.indices) return snapshot
        queueIndex += 1
        return startCurrentTrack()
    }

    fun skipPrevious(): SoloistPlaybackSnapshot {
        if (queueIndex - 1 !in queue.indices) return snapshot
        queueIndex -= 1
        return startCurrentTrack()
    }

    fun stop(): SoloistPlaybackSnapshot {
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        generation += 1
        observedRemotePlayingForGen = -1
        currentTrackStartedRemotely = false
        playbackSpeed = 0.0
        positionAnchorValueMs = 0L
        positionAnchorTimeMs = nowMs()
        backend.stopRemoteAndRelease()
        return emit(
            snapshot.copy(
                paired = config != null,
                serverUrl = config?.baseUrl.orEmpty(),
                deviceName = snapshot.deviceName.ifBlank { config?.deviceName.orEmpty() },
                phase = SoloistPlaybackPhase.IDLE,
                positionMs = 0L,
                detail = "已停止云端 Soloist 播放"
            )
        )
    }

    fun clearConfig(): SoloistPlaybackSnapshot {
        generation += 1
        observedRemotePlayingForGen = -1
        currentTrackStartedRemotely = false
        playbackSpeed = 0.0
        positionAnchorValueMs = 0L
        positionAnchorTimeMs = nowMs()
        queue = emptyList()
        queueIndex = -1
        backend.stopRemoteAndRelease()
        return emit(
            SoloistPlaybackSnapshot(
                paired = false,
                phase = SoloistPlaybackPhase.IDLE,
                detail = "已清除云端 Soloist 服务器配置"
            )
        )
    }

    fun probeStatus(): SoloistPlaybackSnapshot {
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        if (config == null) {
            return emit(
                snapshot.copy(
                    paired = false,
                    serverUrl = "",
                    phase = SoloistPlaybackPhase.ERROR,
                    detail = UNPAIRED_MESSAGE
                )
            )
        }
        val currentGen = generation
        val updated =
            emit(
                snapshot.copy(
                    paired = true,
                    serverUrl = config.baseUrl,
                    deviceName = snapshot.deviceName.ifBlank { config.deviceName },
                    detail = "正在检测云端 Soloist 服务器状态…"
                )
            )
        backend.probeRemoteStatus(currentGen)
        return updated
    }

    fun onProbeSucceeded(status: SoloistBridgeStatus): SoloistPlaybackSnapshot {
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        val device = status.deviceName.ifBlank { snapshot.deviceName.ifBlank { config?.deviceName.orEmpty() } }
        val quality = formatSoloistAudioQuality(status).ifBlank { snapshot.audioQuality }
        val healthError = checkServerReadinessError(status)
        if (healthError != null) {
            return emit(
                snapshot.copy(
                    paired = config != null,
                    serverUrl = config?.baseUrl.orEmpty(),
                    deviceName = device,
                    audioQuality = quality,
                    phase = if (snapshot.active) snapshot.phase else SoloistPlaybackPhase.ERROR,
                    detail = healthError
                )
            )
        }

        val versionSuffix = status.soloistVersion.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        val deviceLabel = device.ifBlank { "云端 Soloist" }
        val qualitySuffix = quality.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        val summary = "服务器在线：$deviceLabel$versionSuffix$qualitySuffix"

        val base =
            snapshot.copy(
                paired = config != null,
                serverUrl = config?.baseUrl.orEmpty(),
                deviceName = device,
                audioQuality = quality,
                phase = if (snapshot.active) snapshot.phase else SoloistPlaybackPhase.IDLE,
                detail = summary
            )
        if (!snapshot.active && status.trackUri.isNotBlank()) {
            return emit(
                base.copy(
                    trackUri = status.trackUri,
                    title = status.trackTitle.ifBlank { base.title },
                    artist = status.trackArtist.ifBlank { base.artist },
                    durationMs = status.durationMs.takeIf { it > 0L } ?: base.durationMs,
                    positionMs = status.positionMs.coerceAtLeast(0L)
                )
            )
        }
        return emit(base)
    }

    fun onProbeFailed(message: String): SoloistPlaybackSnapshot {
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        return emit(
            snapshot.copy(
                paired = config != null,
                serverUrl = config?.baseUrl.orEmpty(),
                phase = if (snapshot.active) snapshot.phase else SoloistPlaybackPhase.ERROR,
                detail = message
            )
        )
    }

    fun onOutputDisconnected(): SoloistPlaybackSnapshot {
        if (!snapshot.active || snapshot.phase == SoloistPlaybackPhase.PAUSED) return snapshot
        val pausedPos = currentInterpolatedPositionMs()
        generation += 1
        observedRemotePlayingForGen = -1
        playbackSpeed = 0.0
        positionAnchorValueMs = pausedPos
        positionAnchorTimeMs = nowMs()
        backend.pauseRemoteAndPlayer(generation)
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.PAUSED,
                positionMs = pausedPos,
                detail = OUTPUT_DISCONNECTED_MESSAGE
            )
        )
    }

    fun onRemotePlayStarted(gen: Int, status: SoloistBridgeStatus): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        val healthError = checkServerReadinessError(status)
        if (healthError != null) {
            backend.stopPlayerOnly()
            return emit(
                snapshot.copy(
                    deviceName = status.deviceName.ifBlank { snapshot.deviceName },
                    audioQuality = formatSoloistAudioQuality(status).ifBlank { snapshot.audioQuality },
                    phase = SoloistPlaybackPhase.ERROR,
                    detail = healthError
                )
            )
        }

        currentTrackStartedRemotely = true
        if (status.playbackStatus.equals("playing", ignoreCase = true)) {
            observedRemotePlayingForGen = gen
        }

        val matchesCurrent =
            status.trackUri.isNotBlank() &&
                (snapshot.trackUri.isBlank() || status.trackUri == snapshot.trackUri)
        val nextTitle = if (matchesCurrent) status.trackTitle.ifBlank { snapshot.title } else snapshot.title
        val nextArtist = if (matchesCurrent) status.trackArtist.ifBlank { snapshot.artist } else snapshot.artist
        val nextDuration =
            if (matchesCurrent) {
                status.durationMs.takeIf { it > 0L } ?: snapshot.durationMs
            } else {
                snapshot.durationMs
            }
        val nextPosition = if (matchesCurrent) status.positionMs.coerceAtLeast(0L) else snapshot.positionMs
        if (matchesCurrent) {
            syncPositionAnchor(positionMs = nextPosition, speed = status.speed)
        }

        return emit(
            snapshot.copy(
                paired = true,
                deviceName = status.deviceName.ifBlank { snapshot.deviceName },
                audioQuality = formatSoloistAudioQuality(status).ifBlank { snapshot.audioQuality },
                trackUri = if (snapshot.trackUri.isBlank()) status.trackUri else snapshot.trackUri,
                title = nextTitle,
                artist = nextArtist,
                durationMs = nextDuration,
                positionMs = nextPosition,
                phase = SoloistPlaybackPhase.BUFFERING,
                detail = "云端已启动解码，正在缓冲音频流…"
            )
        )
    }

    fun onRemoteCommandFailed(gen: Int, message: String): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        backend.stopPlayerOnly()
        playbackSpeed = 0.0
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.ERROR,
                detail = message
            )
        )
    }

    fun onRemoteStatusUpdate(gen: Int, status: SoloistBridgeStatus): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        if (snapshot.phase != SoloistPlaybackPhase.PLAYING &&
            snapshot.phase != SoloistPlaybackPhase.BUFFERING
        ) {
            return snapshot
        }

        val healthError = checkServerReadinessError(status)
        if (healthError != null) {
            backend.stopPlayerOnly()
            playbackSpeed = 0.0
            return emit(
                snapshot.copy(
                    deviceName = status.deviceName.ifBlank { snapshot.deviceName },
                    audioQuality = formatSoloistAudioQuality(status).ifBlank { snapshot.audioQuality },
                    phase = SoloistPlaybackPhase.ERROR,
                    detail = healthError
                )
            )
        }

        val device = status.deviceName.ifBlank { snapshot.deviceName }
        val quality = formatSoloistAudioQuality(status).ifBlank { snapshot.audioQuality }
        val remoteStatus = status.playbackStatus.lowercase()

        if (remoteStatus == "playing") {
            observedRemotePlayingForGen = gen
        } else if (observedRemotePlayingForGen == gen && remoteStatus == "idle") {
            if (queueIndex + 1 in queue.indices) {
                queueIndex += 1
                return startCurrentTrack()
            }
            backend.stopPlayerOnly()
            playbackSpeed = 0.0
            val finalPos = snapshot.durationMs.coerceAtLeast(snapshot.positionMs)
            positionAnchorValueMs = finalPos
            positionAnchorTimeMs = nowMs()
            return emit(
                snapshot.copy(
                    deviceName = device,
                    audioQuality = quality,
                    phase = SoloistPlaybackPhase.ENDED,
                    positionMs = finalPos,
                    detail = "当前队列已播完"
                )
            )
        } else if (observedRemotePlayingForGen == gen &&
            remoteStatus == "paused" &&
            snapshot.phase == SoloistPlaybackPhase.PLAYING
        ) {
            backend.stopPlayerOnly()
            playbackSpeed = 0.0
            val pausedPos = status.positionMs.coerceAtLeast(0L)
            positionAnchorValueMs = pausedPos
            positionAnchorTimeMs = nowMs()
            return emit(
                snapshot.copy(
                    deviceName = device,
                    audioQuality = quality,
                    phase = SoloistPlaybackPhase.PAUSED,
                    positionMs = pausedPos,
                    detail = "已在云端暂停"
                )
            )
        } else if (remoteStatus == "error" && status.lastError.isNotBlank()) {
            backend.stopPlayerOnly()
            playbackSpeed = 0.0
            return emit(
                snapshot.copy(
                    deviceName = device,
                    audioQuality = quality,
                    phase = SoloistPlaybackPhase.ERROR,
                    detail = status.lastError.take(180)
                )
            )
        }

        // Ignore stale track metadata from the previous track until Soloist settles on the new track
        // or advances to a known queued track after playback has started.
        val matchingQueueIdx =
            if (status.trackUri.isNotBlank()) {
                queue.indexOfFirst { it.uri == status.trackUri }
            } else {
                -1
            }
        val shouldApplyTrack =
            status.trackUri.isNotBlank() &&
                (status.trackUri == snapshot.trackUri ||
                    snapshot.trackUri.isBlank() ||
                    observedRemotePlayingForGen == gen)

        var nextUri = snapshot.trackUri
        var nextTitle = snapshot.title
        var nextArtist = snapshot.artist
        var nextDuration = snapshot.durationMs
        var nextPosition =
            if (snapshot.phase == SoloistPlaybackPhase.PLAYING) {
                currentInterpolatedPositionMs()
            } else {
                snapshot.positionMs
            }

        if (shouldApplyTrack) {
            if (matchingQueueIdx >= 0) {
                queueIndex = matchingQueueIdx
            }
            nextUri = status.trackUri
            nextTitle = status.trackTitle.ifBlank { snapshot.title }
            nextArtist = status.trackArtist.ifBlank { snapshot.artist }
            nextDuration = status.durationMs.takeIf { it > 0L } ?: snapshot.durationMs
            nextPosition = status.positionMs.coerceAtLeast(0L)
            syncPositionAnchor(
                positionMs = nextPosition,
                speed = if (remoteStatus == "playing") status.speed.takeIf { it > 0.0 } ?: 1.0 else 0.0
            )
        }

        val nextDetail =
            if (snapshot.phase == SoloistPlaybackPhase.PLAYING) {
                buildPlayingDetail(quality)
            } else {
                snapshot.detail
            }

        return emit(
            snapshot.copy(
                deviceName = device,
                audioQuality = quality,
                trackUri = nextUri,
                title = nextTitle,
                artist = nextArtist,
                durationMs = nextDuration,
                positionMs = nextPosition,
                queueIndex = queueIndex,
                queueSize = queue.size,
                detail = nextDetail
            )
        )
    }

    fun onPlayerBuffering(gen: Int): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        if (snapshot.phase == SoloistPlaybackPhase.PAUSED ||
            snapshot.phase == SoloistPlaybackPhase.IDLE ||
            snapshot.phase == SoloistPlaybackPhase.ENDED ||
            snapshot.phase == SoloistPlaybackPhase.ERROR
        ) {
            return snapshot
        }
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.BUFFERING,
                detail = "正在缓冲云端音频流…"
            )
        )
    }

    fun onPlayerPlaying(gen: Int): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        if (snapshot.phase == SoloistPlaybackPhase.PAUSED ||
            snapshot.phase == SoloistPlaybackPhase.IDLE ||
            snapshot.phase == SoloistPlaybackPhase.ENDED ||
            snapshot.phase == SoloistPlaybackPhase.ERROR
        ) {
            return snapshot
        }
        if (playbackSpeed <= 0.0) {
            syncPositionAnchor(positionMs = snapshot.positionMs, speed = 1.0)
        }
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.PLAYING,
                detail = buildPlayingDetail(snapshot.audioQuality)
            )
        )
    }

    fun onPlayerPausedBySystem(gen: Int): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        if (snapshot.phase != SoloistPlaybackPhase.PLAYING &&
            snapshot.phase != SoloistPlaybackPhase.BUFFERING
        ) {
            return snapshot
        }
        val pausedPos = currentInterpolatedPositionMs()
        generation += 1
        observedRemotePlayingForGen = -1
        playbackSpeed = 0.0
        positionAnchorValueMs = pausedPos
        positionAnchorTimeMs = nowMs()
        backend.pauseRemoteAndPlayer(generation)
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.PAUSED,
                positionMs = pausedPos,
                detail = "已暂停（系统音频焦点或设备变化）"
            )
        )
    }

    fun onPlayerEnded(gen: Int): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        if (snapshot.phase != SoloistPlaybackPhase.PLAYING &&
            snapshot.phase != SoloistPlaybackPhase.BUFFERING
        ) {
            return snapshot
        }
        playbackSpeed = 0.0
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.ERROR,
                detail = "云端音频流已断开，可点击播放重新连接"
            )
        )
    }

    fun onPlayerError(gen: Int, message: String): SoloistPlaybackSnapshot {
        if (gen != generation) return snapshot
        playbackSpeed = 0.0
        return emit(
            snapshot.copy(
                phase = SoloistPlaybackPhase.ERROR,
                detail = message
            )
        )
    }

    private fun startCurrentTrack(): SoloistPlaybackSnapshot {
        val item = queue[queueIndex]
        val config = runCatching { backend.loadStoredConfig() }.getOrNull()
        if (config == null) {
            currentTrackStartedRemotely = false
            return emit(
                snapshot.copy(
                    paired = false,
                    serverUrl = "",
                    phase = SoloistPlaybackPhase.ERROR,
                    trackUri = item.uri,
                    title = item.title,
                    artist = item.artist,
                    positionMs = 0L,
                    durationMs = 0L,
                    queueIndex = queueIndex,
                    queueSize = queue.size,
                    detail = UNPAIRED_MESSAGE
                )
            )
        }
        if (!backend.hasAllowedOutput()) {
            currentTrackStartedRemotely = false
            playbackSpeed = 0.0
            return emit(
                snapshot.copy(
                    paired = true,
                    serverUrl = config.baseUrl,
                    deviceName = snapshot.deviceName.ifBlank { config.deviceName },
                    phase = SoloistPlaybackPhase.PAUSED,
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
        observedRemotePlayingForGen = -1
        currentTrackStartedRemotely = false
        syncPositionAnchor(positionMs = 0L, speed = 0.0)

        val upcomingUris =
            queue
                .drop(queueIndex + 1)
                .take(MAX_REMOTE_QUEUE_URIS)
                .map { it.uri }

        val updated =
            emit(
                SoloistPlaybackSnapshot(
                    paired = true,
                    phase = SoloistPlaybackPhase.CONNECTING,
                    serverUrl = config.baseUrl,
                    deviceName = snapshot.deviceName.ifBlank { config.deviceName },
                    audioQuality = snapshot.audioQuality,
                    trackUri = item.uri,
                    title = item.title,
                    artist = item.artist,
                    positionMs = 0L,
                    durationMs = 0L,
                    detail = "正在通知云端 Soloist 播放…",
                    queueIndex = queueIndex,
                    queueSize = queue.size
                )
            )
        backend.startRemotePlay(item = item, queueUris = upcomingUris, generation = currentGen)
        return updated
    }

    private fun checkServerReadinessError(status: SoloistBridgeStatus): String? =
        when {
            status.soloistExpired -> EXPIRED_BUILD_MESSAGE
            !status.soloistConnected -> "已连上 Bridge，但服务器 Soloist 进程尚未就绪"
            !status.loggedIn -> "服务器 Soloist 尚未完成首次 Spotify Connect 配对"
            else -> null
        }

    private fun syncPositionAnchor(positionMs: Long, speed: Double) {
        positionAnchorValueMs = positionMs.coerceAtLeast(0L)
        positionAnchorTimeMs = nowMs()
        playbackSpeed = speed.coerceAtLeast(0.0)
    }

    private fun currentInterpolatedPositionMs(): Long {
        if (snapshot.phase != SoloistPlaybackPhase.PLAYING || playbackSpeed <= 0.0 || positionAnchorTimeMs <= 0L) {
            return snapshot.positionMs
        }
        val elapsed = (nowMs() - positionAnchorTimeMs).coerceAtLeast(0L)
        val computed = positionAnchorValueMs + (elapsed * playbackSpeed).toLong()
        val duration = snapshot.durationMs
        return if (duration > 0L) computed.coerceAtMost(duration) else computed
    }

    private fun buildPlayingDetail(audioQuality: String): String =
        if (audioQuality.isNotBlank()) {
            "云端 Soloist 播放中 · $audioQuality"
        } else {
            "云端 Soloist 播放中"
        }

    private fun emit(next: SoloistPlaybackSnapshot): SoloistPlaybackSnapshot {
        snapshot = next
        onStateChanged(next)
        return next
    }

    companion object {
        private const val MAX_REMOTE_QUEUE_URIS = 15
        internal const val UNPAIRED_MESSAGE = "尚未配置云端 Soloist 服务器，请先扫码配对"
        internal const val HEADPHONES_ONLY_BLOCKED_MESSAGE =
            "已开启仅蓝牙耳机模式，请连接耳机或在「实验与工具」关闭"
        internal const val OUTPUT_DISCONNECTED_MESSAGE = "蓝牙耳机已断开，已自动暂停防外放"
        internal const val EXPIRED_BUILD_MESSAGE =
            "Soloist 90 天构建已过期，请在服务器执行 update-soloist.sh 更新"
    }
}

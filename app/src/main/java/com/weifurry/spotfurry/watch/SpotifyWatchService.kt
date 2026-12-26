package com.weifurry.spotfurry.watch

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.playback.watchPlayback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.mozilla.geckoview.GeckoSession

class SpotifyWatchService : Service() {
    private var connection: WatchConnection? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val number = intent?.getLongExtra(TICKET, -1L)
        val pending = state.value?.takeIf { it.request.number == number }
        if (intent?.action == START && pending?.stage == WatchStage.LOADING && connection == null) {
            val run = WatchConnection(this, pending, { state.value = it }) { stopped, end ->
                if (connection === stopped) {
                    connection = null
                    active = null
                    state.value = end
                    stopSelf()
                }
            }
            connection = run
            active = run
            run.start()
        } else if (connection != null && pending != null) {
            WatchAction.entries.firstOrNull { it.name == intent?.action }?.let { command ->
                control(pending.request.number, command)
            }
        } else if (connection == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (state.value?.stage != WatchStage.PLAYING) connection?.finish()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        connection?.finish()
        super.onDestroy()
    }

    internal companion object {
        private const val START = "com.weifurry.spotfurry.WATCH_START"
        const val TICKET = "watch_ticket"
        private val state = MutableStateFlow<WatchStatus?>(null)
        val status = state.asStateFlow()
        private var active: WatchConnection? = null
        private var sequence = SystemClock.elapsedRealtimeNanos()

        fun play(context: Context, account: SpotifySession, songs: List<SpotifyLibrarySong>): Boolean {
            if (account.watchAccess() != WatchAccess.GRANTED || songs.isEmpty()) return false
            val current = active
            val epoch = current?.status?.request?.epoch ?: watchPlayback.remoteEpoch ?: return false
            val request = WatchRequest(++sequence, account.accountGeneration(), epoch, songs.toList())
            if (current != null) return current.select(request)
            if (state.value?.stage == WatchStage.LOADING) return false
            val initial = WatchStatus(request)
            state.value = initial
            try {
                checkNotNull(context.startService(Intent(context, SpotifyWatchService::class.java)
                    .setAction(START).putExtra(TICKET, request.number)))
            } catch (_: RuntimeException) {
                state.value = initial.copy(stage = WatchStage.FAILED,
                    issue = WatchIssue("W-SERVICE", "系统未允许启动播放服务，请保持应用在前台再重试。"))
            }
            return true
        }

        fun control(number: Long, action: WatchAction, position: Long = 0L) {
            if (state.value?.request?.number != number) return
            val current = active
            if (current != null) current.control(action, position)
            else if (action == WatchAction.STOP) state.value = null
        }

        fun activationTab(number: Long): GeckoSession? = active?.takeIf {
            it.status.request.number == number && it.status.showBrowser
        }?.activationTab

        fun accountChanged(generation: Long) {
            val current = state.value ?: return
            if (current.request.account != generation) control(current.request.number, WatchAction.STOP)
        }
    }
}

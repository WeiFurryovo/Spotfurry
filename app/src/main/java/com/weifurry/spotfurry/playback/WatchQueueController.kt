package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.presentation.model.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Identity, not the catalog ID or even the slot, distinguishes successive plans. */
internal class WatchAhead(val owner: Long, val item: WatchQueueItem)

/** A fresh identity for each confirmed Desktop queue, preserved only for moves within it. */
internal class WatchQueueLease(val owner: LibraryBinding)

internal data class WatchQueueView(
    val session: Long,
    val source: String,
    val current: WatchQueueItem,
    val upcoming: List<WatchQueueItem>,
    val shuffle: Boolean,
    val repeat: RepeatMode,
    val canPrevious: Boolean,
    val canNext: Boolean,
    val busy: Boolean,
    val message: String? = null,
    val sourceKey: String = ""
)

/** Only application-scoped ports. Never retain a chooser, Activity, or a MediaController here. */
internal class QueuePorts(
    val router: SpotifyTrackRouter,
    val account: Long,
    val valid: () -> Boolean,
    val load: QueuePageLoader,
    val metadata: (SpotifyLibrarySong) -> Unit
)

/** Main-looper single writer. The service owns terminal events; closing a screen isn't one. */
internal class WatchQueueController(private val hub: PlaybackCoordinator, private val scope: CoroutineScope) {
    private class Session(
        val id: Long, val ports: QueuePorts, val pages: QueuePages, var order: WatchQueueOrder,
        var repeat: RepeatMode, var phase: WatchPhase,
        val manual: ArrayDeque<WatchQueueItem> = ArrayDeque(),
        var nextManualSlot: Int = -1,
        val playingItem: WatchQueueItem = order.item
    ) {
        var upcoming: List<WatchQueueOrder> = emptyList()
        var next: WatchQueueOrder? = null
        val plannedItem: WatchQueueItem?
            get() = when {
                repeat == RepeatMode.Track -> playingItem
                manual.isNotEmpty() -> manual.first()
                else -> next?.item
            }
        var dispatch: WatchQueueItem? = null
        var interrupted = 0L
        var ending = false
        var automatic = false
        var lookup: Job? = null
    }

    private val state = MutableStateFlow<WatchQueueView?>(null)
    val view = state.asStateFlow()
    private val lease = MutableStateFlow<WatchQueueLease?>(null)
    val connectLease = lease.asStateFlow()
    private val candidate = MutableStateFlow<WatchAhead?>(null)
    val ahead: StateFlow<WatchAhead?> = candidate.asStateFlow()
    private var session: Session? = null
    private var preview: Job? = null
    private var switching = false

    private fun live(current: Session): Boolean {
        val active = hub.active.value ?: return false
        return current === session && active.id == current.id && active.source == WatchSource.PLAYPLAY &&
            active.track.catalogTrackId == current.playingItem.song.id && active.track.phase == current.phase &&
            current.ports.valid()
    }

    private fun offer(current: Session) {
        val target = current.plannedItem ?: return
        if (switching || current.ending || current.phase != WatchPhase.PLAYING ||
            candidate.value != null || !live(current)) return
        candidate.value = WatchAhead(current.id, target)
    }

    /** A read-only capability check. The provider can synchronously invalidate the plan. */
    fun mayPrepare(target: WatchAhead): Boolean {
        val current = session ?: return false
        val plan = current.plannedItem ?: return false
        val ports = current.ports
        fun valid() = !switching && !current.ending && current.id == target.owner &&
            current.phase == WatchPhase.PLAYING && candidate.value === target && current.plannedItem == plan &&
            plan == target.item && live(current)
        if (!valid()) return false
        val seed = if (plan.slot < 0) WatchQueuePage.single(plan.song).select(0) else current.next?.seed ?: current.order.seed
        val selection = SpotifySelection(plan.song, ports.account, seed)
        return ports.router.watchAccess(selection) == SpotifyWatchAccess.READY && valid()
    }

    /** Only the actual automatic START may reuse this occurrence, including while the old owner waits. */
    fun handoff(id: Long, trackId: String): WatchAhead? {
        val current = session ?: return null
        val target = candidate.value ?: return null
        return target.takeIf {
            switching && current.automatic && current.ending && current.id == id && it.owner == id &&
                current.phase != WatchPhase.PAUSED && current.dispatch == it.item &&
                it.item.song.id == trackId && live(current)
        }
    }

    fun owns(id: Long) = session?.let { it.id == id && it.ports.valid() } == true
    fun ending(id: Long) = session?.let { it.id == id && it.ending } == true
    fun canReplace(id: Long) = switching && owns(id)
    fun automatic(id: Long) = session?.let { it.id == id && it.automatic } == true

    /** Called synchronously by the publisher, not by a potentially conflated Flow collector. */
    fun published(active: ActivePlayback?) {
        val old = session ?: return
        if (active?.id != old.id || active.source != WatchSource.PLAYPLAY ||
            active.track.catalogTrackId != old.playingItem.song.id || !old.ports.valid()) {
            preview?.cancel()
            preview = null
            state.value = null
            // A synchronous publisher handoff leaves a short gap before the next real receipt.
            // Keep only the socket in that gap: owns(), the view and commands are all revoked.
            if (old.dispatch == null || !old.ports.valid()) lease.value = null
            session = null
            candidate.value = null
            old.lookup?.cancel()
            return
        }
        if (active.track.phase == old.phase) return
        old.phase = active.track.phase
        when (old.phase) {
            WatchPhase.PLAYING -> offer(old)
            WatchPhase.WAITING -> if (!old.automatic) candidate.value = null
            WatchPhase.PAUSED -> {
                // A pause/focus loss during lookup invalidates dispatch, even if followed by resume.
                old.interrupted++
                candidate.value = null
                old.lookup?.cancel()
            }
        }
    }

    fun accountChanged() = published(hub.active.value)

    /** The first request stays fenced by the chooser until dispatch. Once sent, keep observing
     * the real receipt even if the watch sleeps and the Activity disappears. */
    suspend fun play(selection: SpotifySelection, ports: QueuePorts, current: () -> Boolean): WatchStartResult {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        val old = session
        if (switching || hub.active.value?.id != old?.id || (old != null && selection.queue == null)) {
            return WatchStartResult.Busy
        }
        if (!ports.valid() || ports.account != selection.account || !current()) return WatchStartResult.Changed
        val seed = selection.queue ?: WatchQueuePage.single(selection.song).select(0) ?: return WatchStartResult.Rejected
        if (seed.song != selection.song) return WatchStartResult.Rejected
        val pages = QueuePages(seed.page, ports.load)
        val change = old?.interrupted
        val idle = hub.remoteEpoch
        begin()
        return scope.async {
            try {
                start(old, ports, pages, WatchQueueOrder.start(seed), RepeatMode.Off) {
                    caller.isActive && current() && old?.interrupted == change && idle == hub.remoteEpoch
                }
            } finally { finish(old) }
        }.await()
    }

    fun toggleShuffle(id: Long) = edit(id) { it.order = it.order.toggleShuffle() }
    fun cycleRepeat(id: Long) = edit(id) {
        it.repeat = when (it.repeat) {
            RepeatMode.Off -> RepeatMode.Queue
            RepeatMode.Queue -> RepeatMode.Track
            RepeatMode.Track -> RepeatMode.Off
        }
    }

    /** Remote options are absolute, not button taps. Refresh the play order at most once. */
    fun setOptions(id: Long, shuffle: Boolean, repeat: RepeatMode): Boolean {
        val old = session ?: return false
        if (switching || old.ending || old.id != id || !live(old)) return false
        if (old.order.shuffle == shuffle && old.repeat == repeat) return true
        if (old.order.shuffle != shuffle) old.order = old.order.toggleShuffle()
        old.repeat = repeat
        refresh(old)
        return true
    }

    private fun edit(id: Long, action: (Session) -> Unit) {
        val old = session ?: return
        if (switching || !owns(id)) return
        action(old)
        refresh(old)
    }

    fun next(id: Long) = move(id, forward = true)
    fun previous(id: Long) = move(id, forward = false)
    fun select(id: Long, slot: Int) = move(id, forward = true, slot = slot)

    /** Appends a playable song to the manual Up-Next queue of the active watch session. */
    fun enqueue(song: SpotifyLibrarySong): Boolean {
        val old = session ?: return false
        if (!song.playable || !old.ports.valid() || old.manual.size >= 50) return false
        old.manual.addLast(WatchQueueItem(old.nextManualSlot--, song))
        if (!switching) refresh(old)
        return true
    }

    /** Only a confirmed PLAYING -> media ended signal may enter here. Never infer it from null. */
    fun naturalEnd(id: Long): Boolean {
        val old = session ?: return false
        if (!owns(id) || old.ending || old.phase != WatchPhase.PLAYING) return false
        if (!switching && state.value?.canNext == false && old.repeat == RepeatMode.Off) return false
        old.ending = true
        // An explicit replacement already in progress wins over automatic advancement.
        if (!switching) {
            old.automatic = true
            move(id, forward = true, natural = true)
        }
        return true
    }

    fun remoteMove(id: Long, forward: Boolean, allowed: () -> Boolean) =
        move(id, forward, allowed = allowed)

    private fun move(id: Long, forward: Boolean, slot: Int? = null, natural: Boolean = false,
                     allowed: () -> Boolean = { true }) {
        val old = session ?: return
        if (switching || !owns(id)) return
        val repeatCurrentManual = natural && old.repeat == RepeatMode.Track && old.playingItem.slot < 0
        val chosenManual = when {
            repeatCurrentManual -> old.playingItem
            slot != null && slot < 0 -> old.manual.firstOrNull { it.slot == slot } ?: return
            slot == null && forward && !(natural && old.repeat == RepeatMode.Track) -> old.manual.firstOrNull()
            else -> null
        }
        val chosen = if (chosenManual != null) null else when {
            slot != null -> old.upcoming.firstOrNull { it.item.slot == slot } ?: return
            natural && old.repeat == RepeatMode.Track -> old.order
            natural -> old.next
            // Stepping back from a manually queued track returns to the anchored collection track.
            !forward && old.playingItem.slot < 0 -> old.order
            // A one-item loop is an automatic plan, not an extra manual preview slot.
            forward -> old.next?.takeUnless { it === old.order }
            else -> null
        }
        val change = old.interrupted
        fun valid() = session === old && old.interrupted == change && old.ports.valid() && allowed()
        begin(natural)
        scope.launch {
            try {
                if (!valid()) return@launch
                if (chosenManual != null) {
                    val remaining = if (repeatCurrentManual) {
                        ArrayDeque(old.manual)
                    } else {
                        ArrayDeque(old.manual.dropWhile { it.slot != chosenManual.slot }.drop(1))
                    }
                    val result = start(
                        old = old, ports = old.ports, pages = old.pages, target = old.order,
                        repeat = old.repeat, current = ::valid,
                        manualQueue = remaining, nextManualSlot = old.nextManualSlot,
                        manualOverride = chosenManual
                    )
                    if (valid() && result != WatchStartResult.Changed) notice(result.label)
                    return@launch
                }
                val target = chosen ?: withTimeout(15_000L) {
                    // Only cancel page I/O. Releasing the prior owner during a real switch
                    // must not cancel observation of the replacement's start receipt.
                    old.lookup = currentCoroutineContext()[Job]
                    try {
                        old.order.step(forward, old.repeat, natural) { old.pages.get(it, ::valid) }
                    } finally { old.lookup = null }
                } ?: run {
                    if (valid() && !old.ending) notice(if (forward) "没有下一首" else "没有上一首")
                    return@launch
                }
                val result = start(
                    old = old, ports = old.ports, pages = old.pages, target = target,
                    repeat = old.repeat, current = ::valid,
                    manualQueue = ArrayDeque(old.manual), nextManualSlot = old.nextManualSlot
                )
                if (valid() && result != WatchStartResult.Changed) notice(result.label)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (valid()) notice("读取队列失败，请重试")
            } finally { finish(old) }
        }
    }

    private fun begin(natural: Boolean = false) {
        switching = true
        if (!natural) candidate.value = null
        preview?.cancel()
        state.value = state.value?.copy(busy = true, message = null)
    }

    private fun notice(message: String) { state.value = state.value?.copy(message = message) }

    private fun finish(old: Session?) {
        switching = false
        if (session == null) lease.value = null
        if (old != null && old.ending && hub.active.value?.id == old.id) hub.stop(old.id)
        if (old != null && session === old) {
            val message = state.value?.message
            refresh(old, message)
        } else {
            // Repeat-track and an immediate preview may already have resolved during start().
            session?.let(::offer)
        }
    }

    private suspend fun start(
        old: Session?, ports: QueuePorts, pages: QueuePages, target: WatchQueueOrder,
        repeat: RepeatMode,
        manualQueue: ArrayDeque<WatchQueueItem> = ArrayDeque(),
        nextManualSlot: Int = -1,
        manualOverride: WatchQueueItem? = null,
        current: () -> Boolean
    ): WatchStartResult {
        fun valid() = session === old && ports.valid() && current()
        if (!valid()) return WatchStartResult.Changed
        val item = manualOverride ?: target.item
        val song = item.song
        val seed = if (manualOverride != null) WatchQueuePage.single(song).select(0) else target.seed
        val expectedId = hub.nextSessionId
        ports.metadata(song)
        if (old != null && pages === old.pages) old.dispatch = item
        val result = try {
            ports.router.requestOnWatch(SpotifySelection(song, ports.account, seed), old?.id, ::valid)
        } finally { old?.dispatch = null }
        if (!ports.valid()) return WatchStartResult.Changed
        if (result != WatchStartResult.Playing && result != WatchStartResult.Paused) return result
        val live = hub.active.value
        if (live?.source != WatchSource.PLAYPLAY || live.id != expectedId || live.track.catalogTrackId != song.id ||
            live.track.phase == WatchPhase.WAITING) return WatchStartResult.Stopped
        val confirmed = Session(
            live.id, ports, pages, target, repeat, live.track.phase,
            manual = manualQueue, nextManualSlot = nextManualSlot, playingItem = item
        )
        session = confirmed
        if (old?.pages !== pages) {
            // The same numeric generation in a Web result is never a Desktop grant.
            lease.value = pages.feed.binding?.takeIf { it.origin == LibraryOrigin.LOCAL }?.let(::WatchQueueLease)
        }
        refresh(confirmed)
        return if (live.track.phase == WatchPhase.PLAYING) WatchStartResult.Playing else WatchStartResult.Paused
    }

    /** Small rolling look-ahead. At most two uncached metadata reads per refresh; no audio
     * prefetch. If the preview can't cross an unavailable page, Next still retries on demand. */
    private fun refresh(current: Session, message: String? = null) {
        preview?.cancel()
        val order = current.order
        val repeat = current.repeat
        val manualItems = current.manual.toList()
        current.upcoming = emptyList()
        current.next = null
        candidate.value = null
        val initial = WatchQueueView(current.id, order.page.feed.label, current.playingItem, manualItems,
            order.shuffle, repeat, canPrevious = true, canNext = true, busy = false,
            message = message, sourceKey = order.page.sourceKey)
        state.value = initial
        offer(current) // Repeat-track and manual queue need no page lookup.
        preview = scope.launch {
            fun valid() = isActive && current === session && current.order === order &&
                current.repeat == repeat && current.ports.valid()
            var previousUnknown = false
            val previous = if (current.playingItem.slot < 0) order else order.step(false, repeat) { offset ->
                current.pages.cached(offset).also { if (it == null) previousUnknown = true }
            }
            var more = false
            val rows = mutableListOf<WatchQueueOrder>()
            var cursor = order
            var budget = 2
            var problem: String? = null
            val limit = (10 - manualItems.size).coerceAtLeast(1)
            try {
                while (rows.size < limit && valid()) {
                    val next = cursor.step(true, repeat) { offset ->
                        current.pages.cached(offset) ?: if (budget-- > 0) current.pages.get(offset, ::valid)
                        else { more = true; null }
                    } ?: break
                    // Even a one-item loop has an automatic successor, but no extra UI row.
                    if (rows.isEmpty() && valid()) {
                        current.next = next
                        offer(current)
                    }
                    if (next.item.slot == order.item.slot) break
                    if (rows.any { it.item.slot == next.item.slot }) break
                    rows.add(next)
                    cursor = next
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                more = true
                problem = "后续列表加载失败，点下一首重试"
            }
            if (!valid()) return@launch
            current.upcoming = rows.toList()
            val combinedUpcoming = manualItems + rows.map { it.item }
            state.value = initial.copy(upcoming = combinedUpcoming,
                canPrevious = current.playingItem.slot < 0 || previousUnknown ||
                    previous?.item?.slot?.let { it != order.item.slot } == true,
                canNext = combinedUpcoming.isNotEmpty() || more, message = message ?: problem)
        }
    }
}

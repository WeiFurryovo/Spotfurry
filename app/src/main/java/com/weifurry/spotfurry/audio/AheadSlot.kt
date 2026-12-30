package com.weifurry.spotfurry.audio

/** Main looper, one queued occurrence. Nothing here has a play operation. */
internal class AheadSlot<P : Any, T : Any>(private val dispose: (T) -> Unit) {
    private var plan: P? = null
    var value: T? = null
        private set
    private var ready = false

    fun matches(candidate: P) = plan === candidate

    fun begin(candidate: P, item: T) {
        clear()
        plan = candidate
        value = item
    }

    fun completed(item: T) {
        if (value === item) ready = true
    }

    // Remember a failed attempt without retaining the source. Don't retry on every player event.
    fun failed(candidate: P) {
        if (plan != null && !matches(candidate)) return
        val old = value
        plan = candidate
        value = null
        ready = false
        old?.let(dispose)
    }

    fun take(candidate: P?): AheadPick<T> {
        val item = value
        val status = when {
            candidate == null || !matches(candidate) -> AheadStatus.COLD
            item == null -> AheadStatus.FAILED
            !ready -> AheadStatus.LATE
            else -> AheadStatus.READY
        }
        // Ownership is transferred exactly once. A late completion must never start playback.
        if (status == AheadStatus.READY) value = null
        clear()
        return AheadPick(status, item.takeIf { status == AheadStatus.READY })
    }

    fun clear() {
        val old = value
        value = null
        plan = null
        ready = false
        old?.let(dispose)
    }
}

internal class AheadPick<T : Any>(val status: AheadStatus, val item: T?)

/** Schedule from player time, not the UI tick. Recheck position after every wake-up. */
internal fun aheadDelayMs(durationMs: Long, positionMs: Long, speed: Float): Long? {
    if (speed != 1f || durationMs <= 0 || positionMs !in 0L until durationMs) return null
    val left = durationMs - positionMs
    if (left < 750L) return null // Not worth starting a second operation right at the end.
    return (left - 8_000L).coerceAtLeast(0L)
}

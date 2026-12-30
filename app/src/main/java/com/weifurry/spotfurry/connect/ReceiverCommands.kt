package com.weifurry.spotfurry.connect

import java.util.UUID

/** Never reuse a registration for another socket. Suppress late echoes in our own foreground UI. */
internal object LocalReceiverIds {
    private val recent = ArrayDeque<String>()
    fun create(): String {
        val id = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").take(40)
        if (recent.size == 16) recent.removeFirst()
        recent.addLast(id)
        return id
    }
    fun contains(id: String) = id in recent
}

/** Deduplicate across reconnects for the lifetime of a single queue. The reply is an acceptance,
 * never a synthetic play/pause receipt. A duplicate may get its prior reply, not a second tap. */
internal class ReceiverCommands {
    private class Receipt(val request: ReceiverRequest, val success: Boolean)
    private val recent = ArrayDeque<Receipt>()
    var last: ReceiverRequest? = null
        private set

    fun handle(
        event: ConnectEvent.Command, device: String, armed: Long?, now: Long, playback: ReceiverPlayback,
        valid: () -> Boolean
    ): Boolean {
        if (!valid() || armed == null || armed != event.session || now - event.receivedAt !in 0L..3000L) return false
        val request = event.request
        val duplicate = recent.firstOrNull { it.request.key == request.key ||
            (it.request.sender == request.sender && it.request.messageId == request.messageId) }
        if (duplicate != null) {
            val prior = duplicate.request
            return duplicate.success && prior.sender == request.sender && prior.messageId == request.messageId &&
                prior.action == request.action && prior.target == request.target &&
                (request.target == null || request.target == device)
        }
        val success = request.sender != device && !LocalReceiverIds.contains(request.sender) &&
            (request.target == null || request.target == device) && request.action != null &&
            playback.execute(armed, request.action, valid)
        if (recent.size >= 64) recent.removeFirst()
        recent.addLast(Receipt(request, success))
        if (success) last = request
        return success
    }
}

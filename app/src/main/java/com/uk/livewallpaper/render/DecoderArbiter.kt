package com.uk.livewallpaper.render

/**
 * Process-wide hardware decoder arbiter to avoid MediaCodec slot exhaustion
 * (e.g., INSUFFICIENT_RESOURCES on OxygenOS 15 / ColorOS 14) when a system
 * live-wallpaper picker preview or in-app preview overlaps with an active
 * background wallpaper service engine.
 */
object DecoderArbiter {

    enum class Priority(val rank: Int) {
        ACTIVE_WALLPAPER(0),
        IN_APP_PREVIEW(1),
        SYSTEM_PREVIEW(2)
    }

    interface Listener {
        fun onYieldDecoder()
    }

    private data class SlotOwner(
        val ownerId: String,
        val priority: Priority,
        val listener: Listener
    )

    private val lock = Any()
    private var activeOwner: SlotOwner? = null

    fun acquire(ownerId: String, priority: Priority, listener: Listener): Boolean {
        var toYield: Listener? = null
        val granted: Boolean
        synchronized(lock) {
            val current = activeOwner
            if (current == null || current.ownerId == ownerId) {
                activeOwner = SlotOwner(ownerId, priority, listener)
                granted = true
            } else if (priority.rank >= current.priority.rank) {
                // Preempt existing owner of lower or equal priority (e.g. new picker instance).
                toYield = current.listener
                activeOwner = SlotOwner(ownerId, priority, listener)
                granted = true
            } else {
                granted = false
            }
        }
        toYield?.let {
            runCatching { it.onYieldDecoder() }
        }
        return granted
    }

    fun release(ownerId: String) {
        synchronized(lock) {
            if (activeOwner?.ownerId == ownerId) {
                activeOwner = null
            }
        }
    }

    fun currentOwnerPriority(): Priority? {
        synchronized(lock) {
            return activeOwner?.priority
        }
    }
}

package com.phonekey.app.net

import com.phonekey.app.protocol.Protocol
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class OutboundFrame(
    val type: Byte,
    val payload: ByteArray
)

/**
 * Lock-protected, non-blocking O(1) outbound queue for TCP input/control frames.
 * Ensures UI touch handlers never block on network I/O.
 */
class OutboundQueue(
    private val maxCapacity: Int = DEFAULT_MAX_CAPACITY
) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val queue = ArrayDeque<OutboundFrame>(64)
    private var finished = false

    /** Set by [finish]. */
    val isFinished: Boolean get() = lock.withLock { finished }

    fun enqueue(type: Byte, payload: ByteArray) {
        lock.withLock {
            if (queue.size >= maxCapacity) {
                // Drop oldest non-control frame to preserve responsiveness under stalls.
                val dropIdx = queue.indexOfFirst { it.type != Protocol.FRAME_CONTROL }
                if (dropIdx >= 0) {
                    queue.removeAt(dropIdx)
                } else {
                    queue.removeFirst()
                }
            }
            queue.addLast(OutboundFrame(type, payload))
            notEmpty.signal()
        }
    }

    fun takeNext(timeoutMs: Long): OutboundFrame? {
        lock.withLock {
            if (queue.isNotEmpty()) {
                return queue.removeFirst()
            }
            if (timeoutMs <= 0L || finished) return null
            notEmpty.await(timeoutMs, TimeUnit.MILLISECONDS)
            return if (queue.isNotEmpty()) queue.removeFirst() else null
        }
    }

    /** Ends all waiting: [takeNext] hands out what is left and then returns null immediately. */
    fun finish() {
        lock.withLock {
            finished = true
            notEmpty.signalAll()
        }
    }

    fun size(): Int = lock.withLock { queue.size }

    companion object {
        const val DEFAULT_MAX_CAPACITY = 512
    }
}

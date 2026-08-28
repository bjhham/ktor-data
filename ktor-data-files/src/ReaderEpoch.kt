package io.ktor.data.files

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Tracks which commit epochs still have an in-flight reader pinned to them, so the writer knows
 * when it's safe to reclaim pages superseded by a given commit. Process-local MVCC only — no
 * crash-safety guarantee is implied.
 */
internal class ReaderEpochTracker {
    private val lock = SynchronizedObject()
    private val openCounts = LinkedHashMap<Long, Int>()

    inline fun <T> pin(epoch: Long, block: () -> T): T {
        synchronized(lock) { openCounts[epoch] = (openCounts[epoch] ?: 0) + 1 }
        try {
            return block()
        } finally {
            synchronized(lock) {
                val remaining = (openCounts[epoch] ?: 1) - 1
                if (remaining <= 0) openCounts.remove(epoch) else openCounts[epoch] = remaining
            }
        }
    }

    /** The oldest epoch any reader is currently pinned to, or [currentEpoch] if none are pinned. */
    fun minActiveEpoch(currentEpoch: Long): Long = synchronized(lock) {
        openCounts.keys.minOrNull() ?: currentEpoch
    }
}

/**
 * Pages superseded by a commit are held here, tagged with the epoch they were superseded at,
 * until no reader could still be looking at that epoch's snapshot.
 */
internal class PendingFree {
    private val entries = mutableListOf<LongArray>() // [pageNumber, supersededAtEpoch]

    fun retire(pageNumber: Long, epoch: Long) {
        entries += longArrayOf(pageNumber, epoch)
    }

    fun sweep(safeBeforeEpoch: Long, allocator: PageAllocator) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry[1] < safeBeforeEpoch) {
                allocator.free(entry[0])
                iterator.remove()
            }
        }
    }
}

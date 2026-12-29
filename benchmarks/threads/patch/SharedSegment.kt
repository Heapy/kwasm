@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.heapy.kwasm

import io.heapy.kwasm.binary.MemoryType
import kotlin.concurrent.atomics.AtomicInt
import kotlinx.coroutines.CompletableDeferred

/** Study only. The port gives each worker disjoint data and performs all communication through atomics. */
@ExperimentalKwasmApi
public class SharedSegment {
    private val lock = AtomicInt(0)
    private val data = ByteArray(4 * 65_536)
    private val sleepers = mutableListOf<AtomicWait>()

    internal fun attach(type: MemoryType): ByteArray {
        require(type.limits.shared && type.limits.min == type.limits.max &&
            type.limits.min == 4uL && type.pageSize == 65_536uL)
        return data
    }

    internal inline fun atomic(body: () -> AtomicWait?): AtomicWait? {
        while (!lock.compareAndSet(0, 1)) {}
        try {
            val wait = body()
            if (wait != null) {
                check(wait.timeoutNanos < 0 && wait.width == 4)
                wait.signal = CompletableDeferred()
                sleepers.add(wait)
            }
            return wait
        } finally {
            lock.store(0)
        }
    }

    // Only the root can be asleep, on a separate event loop. No undispatched resumption.
    internal fun wake(address: Long, count: Long): Int {
        val i = sleepers.indexOfFirst { it.address == address }
        if (count == 0L || i < 0) return 0
        check(sleepers.size == 1)
        check(sleepers.removeAt(i).signal!!.complete(Unit))
        return 1
    }
}

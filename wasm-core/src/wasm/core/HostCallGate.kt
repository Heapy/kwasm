package io.heapy.kwasm

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Serialize an adapter's multi-export operation, including its memory copies.
 * A blocking bridge cannot safely wait for a caller on the same thread.
 */
@InternalKwasmApi
public suspend fun <T> Instance.withHostCall(
    blocking: Boolean = false,
    block: suspend () -> T,
): T = store.hostCalls.run(this, blocking, block)

/** A per-store key preserves ownership even through a call into another store. */
internal class HostCallGate : CoroutineContext.Key<HostCallGate.Lease> {
    internal class Lease(override val key: HostCallGate) : CoroutineContext.Element

    private val mutex = Mutex()
    val busy: Boolean get() = mutex.isLocked

    fun requireAccess(context: CoroutineContext) {
        val lease = context[this]
        check(if (lease == null) !busy else mutex.holdsLock(lease)) {
            "store is reserved by a host call"
        }
    }

    suspend fun <T> run(instance: Instance, blocking: Boolean, block: suspend () -> T): T {
        check(currentCoroutineContext()[this] == null) { "a host call cannot re-enter its store" }
        val lease = Lease(this)
        if (blocking) {
            check(mutex.tryLock(lease)) { "a blocking host call cannot wait for a busy store" }
        } else {
            mutex.lock(lease)
        }
        try {
            instance.store.requireNotRunning()
            return withContext(lease) { block() }
        } finally {
            mutex.unlock(lease)
        }
    }
}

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
    protocol: String,
    blocking: Boolean = false,
    resume: Boolean = false,
    block: suspend HostCall.() -> T,
): T = store.hostCalls.run(this, protocol, blocking, resume, block)

/** Only the dispatch export has a portable return path. Setup and cleanup cannot be captured. */
@InternalKwasmApi
public class HostCall internal constructor(
    internal val instance: Instance,
    private val protocol: String,
    private val restored: RuntimeHostSnapshot?,
) {
    private var encodeReturn: (() -> ByteArray)? = null
    internal val resuming: RuntimeHostSnapshot? get() = if (encodeReturn == null) null else restored

    public val restoredPayload: ByteArray? get() = restored?.payload()

    internal fun capture(): RuntimeHostSnapshot {
        val encode = encodeReturn ?: throw SnapshotStateException("host call is in setup or cleanup")
        return restored ?: RuntimeHostSnapshot(protocol, encode())
    }

    /** Encode the adapter's immutable return state only if a snapshot is requested. */
    public suspend fun dispatch(
        function: ExportedFunction,
        arguments: List<Value>,
        payload: () -> ByteArray,
    ): List<Value> {
        check(restored == null && function.instance === instance)
        return returningTo(payload) { function.invoke(arguments) }
    }

    public suspend fun resumeDispatch(): List<Value> =
        returningTo(checkNotNull(restored)::payload) { instance.resume() }

    private suspend inline fun returningTo(noinline encode: () -> ByteArray, call: () -> List<Value>): List<Value> {
        check(instance.store.hostCalls.active === this && encodeReturn == null)
        encodeReturn = encode
        return try {
            call()
        } finally {
            encodeReturn = null
        }
    }
}

/** A per-store key preserves ownership even through a call into another store. */
internal class HostCallGate : CoroutineContext.Key<HostCallGate.Lease> {
    internal class Lease(override val key: HostCallGate) : CoroutineContext.Element

    private val mutex = Mutex()
    val busy: Boolean get() = mutex.isLocked
    var active: HostCall? = null
        private set
    var restored: RuntimeHostSnapshot? = null

    fun requireAccess(context: CoroutineContext) {
        val lease = context[this]
        check(if (lease == null) !busy else mutex.holdsLock(lease)) {
            "store is reserved by a host call"
        }
    }

    fun capture(instance: Instance): RuntimeHostSnapshot? {
        val call = active ?: return restored
        if (call.instance !== instance) throw SnapshotStateException("host call belongs to another instance")
        return call.capture()
    }

    fun beginResume() {
        if (restored !== active?.resuming) {
            throw SnapshotStateException("resume through the ${restored?.participantId} host adapter")
        }
        restored = null
    }

    suspend fun <T> run(
        instance: Instance,
        protocol: String,
        blocking: Boolean,
        resume: Boolean,
        block: suspend HostCall.() -> T,
    ): T {
        require(protocol.isNotBlank() && '\u0000' !in protocol)
        check(currentCoroutineContext()[this] == null) { "a host call cannot re-enter its store" }
        val lease = Lease(this)
        if (blocking) {
            check(mutex.tryLock(lease)) { "a blocking host call cannot wait for a busy store" }
        } else {
            mutex.lock(lease)
        }
        try {
            instance.store.requireNotRunning()
            if (resume) {
                instance.store.requireRestoredInstance(instance)
                if (restored?.participantId != protocol) {
                    throw SnapshotStateException("no restored host call for $protocol")
                }
            } else if (instance.store.hasRestoredExecution) {
                throw SnapshotStateException("resume the restored execution before starting a host call")
            }
            val call = HostCall(instance, protocol, restored)
            active = call
            return withContext(lease) { call.block() }
        } finally {
            active = null
            mutex.unlock(lease)
        }
    }
}

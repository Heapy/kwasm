package io.heapy.kwasm

import io.heapy.kwasm.ir.VectorInterrupt
import io.heapy.kwasm.ir.VectorSignalPoll
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.minusAssign
import kotlin.concurrent.atomics.plusAssign
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Calls and back-edges must observe all pending requests. Use one atomic load
 * on the hot path and modify individual bits only when a request changes.
 * In particular, resuming a pause must never erase a concurrent cancellation.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class CheckpointSignals : VectorSignalPoll {
    @Volatile override var interrupt: VectorInterrupt? = null
    @Volatile var compiledInterrupt: VectorInterrupt? = null
    override fun advance(): Boolean = !pending
    var counters: ExecutionCounters? = null
    // The low two bits are independent cancellation flags. Count unresolved
    // pauses above them so one resume cannot clear a concurrent request.
    private val bits = AtomicLong(0L)

    override val pending: Boolean get() = bits.load() != 0L
    val pause: Boolean get() = bits.load() ushr 2 != 0L
    var invocationCancelled: Boolean
        get() = bits.load() and INVOCATION != 0L
        set(value) = setFlag(INVOCATION, value)
    val storeCancelled: Boolean get() = bits.load() and STORE != 0L

    fun cancelStore() = setFlag(STORE, true)

    fun requestPause() {
        bits += PAUSE
        interrupt?.request()
        compiledInterrupt?.request()
    }

    fun releasePauses(count: Long) {
        bits -= count * PAUSE
    }

    private fun setFlag(mask: Long, value: Boolean) {
        while (true) {
            val current = bits.load()
            val next = if (value) current or mask else current and mask.inv()
            if (next == current || bits.compareAndSet(current, next)) {
                if (value) {
                    interrupt?.request()
                    compiledInterrupt?.request()
                }
                return
            }
        }
    }

    private companion object {
        const val INVOCATION = 1L
        const val STORE = 2L
        const val PAUSE = 4L
    }
}

private data class PauseState(
    val requested: Long = 0,
    val resumed: Long = 0,
    val parked: Boolean = false,
    val closed: Boolean = false,
)

/**
 * Thread-safe control surface for a coroutine-confined [Store].
 *
 * Refuelling and pause requests may originate on another dispatcher. All guest
 * state remains confined to the coroutine currently executing the store.
 */
@ExperimentalKwasmApi
public class StoreController internal constructor(initialFuel: Long) {
    private val fuelState = MutableStateFlow(initialFuel)
    private val pauses = MutableStateFlow(PauseState())
    internal val signals = CheckpointSignals()
    internal val pausePending: Boolean get() = signals.pause

    /**
     * Fuel remaining as of the last settlement.
     *
     * Unit costs accumulate in the executing coroutine. This flow publishes
     * the balance before guest suspension, host imports and invocation exit.
     * [Store.fuel] includes the current slice when read by the execution owner.
     */
    public val fuel: StateFlow<Long> = fuelState.asStateFlow()

    public fun addFuel(amount: Long) {
        require(amount > 0) { "fuel amount must be positive" }
        fuelState.update { current ->
            if (Long.MAX_VALUE - current < amount) Long.MAX_VALUE else current + amount
        }
    }

    public fun requestPause(): PauseHandle {
        // Publish the signal first. Once a handle is visible a concurrent
        // resume can immediately release all generations through that handle.
        signals.requestPause()
        while (true) {
            val current = pauses.value
            if (current.closed) {
                signals.releasePauses(1)
                error("store lifetime has ended")
            }
            val generation = current.requested + 1
            if (pauses.compareAndSet(current, current.copy(requested = generation))) {
                return PauseHandle(generation, this)
            }
        }
    }

    internal fun tryConsumeFuel(cost: Long): Boolean {
        require(cost >= 0) { "instruction fuel cost must not be negative" }
        if (cost == 0L) return true
        while (true) {
            val current = fuelState.value
            if (current < cost) return false
            if (fuelState.compareAndSet(current, current - cost)) return true
        }
    }

    internal fun canPayFuel(cost: Long): Boolean {
        require(cost >= 0) { "instruction fuel cost must not be negative" }
        return fuelState.value >= cost
    }

    internal fun fuelValue(): Long = fuelState.value

    internal suspend fun awaitFuel(minimum: Long) {
        fuelState.first { it >= minimum }
    }

    internal suspend fun awaitPaused(generation: Long) {
        val state = pauses.first { it.parked || it.resumed >= generation }
        check(!state.closed) { "store lifetime has ended" }
        check(state.resumed < generation) { "pause $generation has already been resumed" }
    }

    internal suspend fun awaitResume() {
        while (true) {
            val current = pauses.value
            if (current.requested == current.resumed) return
            if (pauses.compareAndSet(current, current.copy(parked = true))) break
        }
        try {
            // Leaving the checkpoint and observing the latest generation must
            // be one transition. A request can still arrive after first wakes.
            while (true) {
                val ready = pauses.first { it.requested == it.resumed }
                if (pauses.compareAndSet(ready, ready.copy(parked = false))) return
            }
        } finally {
            // Cancellation also ends the parked interval.
            pauses.update { if (it.parked) it.copy(parked = false) else it }
        }
    }

    internal fun resumePause(generation: Long) {
        while (true) {
            val current = pauses.value
            if (current.resumed >= generation) return
            if (pauses.compareAndSet(current, current.copy(resumed = generation))) {
                signals.releasePauses(generation - current.resumed)
                return
            }
        }
    }

    internal fun endLifetime() {
        signals.cancelStore()
        while (true) {
            val current = pauses.value
            if (current.closed) return
            val closed = current.copy(closed = true, resumed = current.requested)
            if (pauses.compareAndSet(current, closed)) {
                signals.releasePauses(current.requested - current.resumed)
                return
            }
        }
    }

    /** Only controller operations can change these values outside the store owner. */
    internal fun prepareRestoreGuard(): () -> Boolean {
        val expectedFuel = fuelState.value
        val expectedPauses = pauses.value
        return { fuelState.value == expectedFuel && pauses.value === expectedPauses }
    }

    internal fun restoreFuel(expected: Long, value: Long) {
        require(value >= 0) { "restored fuel must not be negative" }
        if (!fuelState.compareAndSet(expected, value)) {
            throw SnapshotStateException("fuel changed while restoring the snapshot")
        }
    }
}

/** Handle for one explicit pause request. */
@ExperimentalKwasmApi
public class PauseHandle internal constructor(
    private val generation: Long,
    private val controller: StoreController,
) {
    /** Wait for an active pause. Throws if the request was released or the store lifetime ended. */
    public suspend fun awaitPaused(): Unit = controller.awaitPaused(generation)

    /** Release this request and all earlier generations. Newer requests remain active. */
    public fun resume(): Unit = controller.resumePause(generation)
}

package io.heapy.kwasm

/**
 * One countdown for all execution tiers. Unit-cost fuel caps a slice at the
 * available balance. Only checkpoints and exits have to account for the burn.
 */
internal class ExecutionMeter(config: StoreConfig, private val controller: StoreController) {
    private var poll: MeteredVectorPoll? = null
    val vectorPoll: MeteredVectorPoll
        get() = poll ?: MeteredVectorPoll(this, controller.signals).also { poll = it }
    private val interval = config.checkpointInterval
    private val sliced = config.fuelEnabled && config.instructionCosts == null
    val costs = if (config.fuelEnabled) config.instructionCosts else null
    var remaining = interval
    private var sliceSize = interval
    private var accrued = 0L
    // Between settlements other coroutines can only add fuel. Up to this
    // accrued cost a full interval fits even without observing a refill.
    private var fullSliceLimit = 0L
    // A cooperative turn borrows at most this many source instructions. The
    // Store's published fuel remains independent and can be refilled concurrently.
    private var quantum = Long.MAX_VALUE
    private val available: Long get() = minOf(controller.fuelValue(), quantum)
    val exhaustedTurn: Boolean get() = quantum != Long.MAX_VALUE && quantum == accrued
    val loopAllowance: Long get() = available - consumed
    val remainingTurn: Long get() = if (sliced) quantum - consumed else quantum

    fun beginTurn(limit: Int) {
        check(accrued == 0L && quantum == Long.MAX_VALUE && limit > 0)
        quantum = limit.toLong()
        fullSliceLimit = 0L
        renew()
    }

    fun countCustomStep() {
        if (quantum != Long.MAX_VALUE) quantum--
    }

    fun endTurn() {
        publish()
        quantum = Long.MAX_VALUE
        fullSliceLimit = 0L
        renew()
    }

    // The difference across one uninterrupted region excludes concurrent refills.
    val consumed: Long get() = accrued + (sliceSize - remaining)
    val fuel: Long
        get() = if (sliced) controller.fuelValue() - consumed else controller.fuelValue()
    val exhausted: Boolean get() = sliced && available == accrued

    /**
     * A pre-instruction poll has already decremented the countdown. Exclude its
     * charge before a listener can observe, interrupt or snapshot the execution.
     */
    fun arrive(beforeInstruction: Boolean) {
        if (sliced) {
            accrued += sliceSize.toLong() - remaining - if (beforeInstruction) 1L else 0L
            sliceSize = remaining.coerceAtLeast(0)
        }
        // A restored poll at zero can immediately park again.
        if (remaining < 0) remaining = 0
    }

    /** The instruction following a pre-instruction poll executes without a second decrement. */
    fun renew(beforeInstruction: Boolean = false) {
        if (sliced) {
            if (beforeInstruction) accrued++
            startSlice(available - accrued)
        } else {
            remaining = interval
        }
    }

    /**
     * Commit a call or backedge only if the next interval can run without another
     * fuel check. On failure leave this slice untouched for source-level replay.
     * [charged] includes the unused part of a short slice, just like the VM countdown.
     */
    fun tryRegisterCheckpoint(charged: Int, required: Int): Int {
        val spent = sliceSize - (interval - charged)
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) check(sliced && spent in 1 until sliceSize && required < interval)
        val cost = accrued + spent
        if (cost <= fullSliceLimit) {
            accrued = cost
            remaining = interval
            sliceSize = interval
            return 0
        }
        val balance = available
        fullSliceLimit = balance - interval
        val available = balance - cost
        if (available <= required) return -1
        accrued = cost
        startSlice(available)
        return interval - remaining
    }

    /** All intervening successful backedges renewed the countdown. Fuel reserved by
     * the executing owner can only increase concurrently. Keep the final iteration unpaid. */
    fun commitLoop(cost: Long, required: Int) {
        if (sliced) {
            accrued += sliceSize - remaining + cost
            val balance = available - accrued
            check(balance > required)
            startSlice(balance)
        } else remaining = interval
    }

    private fun startSlice(balance: Long) {
        sliceSize = minOf(interval.toLong(), balance).toInt()
        remaining = sliceSize
    }

    /** Publish the exact balance before parking, entering the host or ending an invocation. */
    fun publish() {
        if (!sliced) return
        arrive(beforeInstruction = false)
        if (accrued == 0L) return
        if (quantum != Long.MAX_VALUE) quantum -= accrued
        check(controller.tryConsumeFuel(accrued)) { "spent more fuel than the reserved slice" }
        fullSliceLimit = 0L
        accrued = 0
    }

    fun restore(countdown: Int, balance: Long) {
        fullSliceLimit = 0L
        accrued = 0
        remaining = if (sliced) minOf(countdown.toLong(), balance).toInt() else countdown
        sliceSize = remaining
    }
}

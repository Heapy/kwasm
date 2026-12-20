package io.heapy.kwasm

/**
 * One countdown for all execution tiers. Unit-cost fuel caps a slice at the
 * available balance. Only checkpoints and exits have to account for the burn.
 */
internal class ExecutionMeter(config: StoreConfig, private val controller: StoreController) {
    private val interval = config.checkpointInterval
    private val sliced = config.fuelEnabled && config.instructionCosts == null
    val costs = if (config.fuelEnabled) config.instructionCosts else null
    var remaining = interval
    private var sliceSize = interval
    private var accrued = 0L
    // Between settlements other coroutines can only add fuel. Up to this
    // accrued cost a full interval fits even without observing a refill.
    private var fullSliceLimit = 0L

    val fuel: Long
        get() = if (sliced) controller.fuelValue() - accrued - (sliceSize - remaining) else controller.fuelValue()
    val exhausted: Boolean get() = sliced && controller.fuelValue() == accrued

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
            startSlice(controller.fuelValue() - accrued)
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
        val balance = controller.fuelValue()
        fullSliceLimit = balance - interval
        val available = balance - cost
        if (available <= required) return -1
        accrued = cost
        startSlice(available)
        return interval - remaining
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

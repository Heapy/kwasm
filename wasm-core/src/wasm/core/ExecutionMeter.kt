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
            sliceSize = minOf(interval.toLong(), controller.fuelValue() - accrued).toInt()
            remaining = sliceSize
        } else {
            remaining = interval
        }
    }

    /** Publish the exact balance before parking, entering the host or ending an invocation. */
    fun publish() {
        if (!sliced) return
        arrive(beforeInstruction = false)
        if (accrued == 0L) return
        check(controller.tryConsumeFuel(accrued)) { "spent more fuel than the reserved slice" }
        accrued = 0
    }

    fun restore(countdown: Int, balance: Long) {
        accrued = 0
        remaining = if (sliced) minOf(countdown.toLong(), balance).toInt() else countdown
        sliceSize = remaining
    }
}

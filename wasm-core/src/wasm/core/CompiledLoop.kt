package io.heapy.kwasm

import io.heapy.kwasm.ir.countedIterations
import io.heapy.kwasm.ir.coversIterations

/**
 * A counted, single-latch loop without calls or label parameters. The kernel executes
 * 1..[limit] iterations, polls between them, and spills locals and the last pre-branch
 * tuple into the frame. Return zero only before the first effect to stay in the VM.
 */
@InternalKwasmApi
public fun interface CountedKernel {
    public fun run(frame: CompiledFrame, limit: Int): Int
}

/** The entry proof and last unpaid branch are shared by static and on-demand foreign code. */
@InternalKwasmApi
public class CompiledLoop(
    private val induction: Int,
    private val limitSlot: Int,
    private val immediate: Int,
    private val step: Int,
    private val comparison: Int,
    private val extent: Long,
    private val iterationCost: Int,
    private val beforeBranch: Int,
    private val branchExit: Int,
    private val kernel: CountedKernel,
) : CompiledCode {
    init {
        require(step != 0 && iterationCost > 0 && beforeBranch in 0 until iterationCost && branchExit > 0)
    }

    override fun run(frame: CompiledFrame, block: Int): Int {
        if (block != 0) return CompiledCode.UNAVAILABLE
        val slots = frame.slots
        val start = slots[induction].toInt()
        val limit = if (limitSlot < 0) immediate else slots[limitSlot].toInt()
        val count = countedIterations(start, limit, step, comparison)
        if (count == 0 || extent != 0L && !coversIterations(start, step, count, extent, frame.byteSize)) {
            return CompiledCode.UNAVAILABLE
        }
        val allowance = frame.iterationLimit(iterationCost, count)
        val done = kernel.run(frame, allowance)
        if (done == 0) return CompiledCode.UNAVAILABLE
        check(done in 1..allowance)
        frame.commitLoop(iterationCost, done - 1, done != count)
        return if (done == count) frame.leave(iterationCost)
        else frame.leave(beforeBranch, branchExit)
    }
}

package io.heapy.kwasm

import io.heapy.kwasm.ir.RegisterPlan
import io.heapy.kwasm.ir.VectorBinding
import io.heapy.kwasm.ir.VectorCopy
import io.heapy.kwasm.ir.VectorFill
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorLoop
import io.heapy.kwasm.ir.VectorLoopCompiler
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorPoll

/** Reused by the confined execution owner. No array or machine address survives a call. */
internal class MeteredVectorPoll(private val meter: ExecutionMeter, private val signals: CheckpointSignals) : VectorPoll {
    private var cost = 0
    private var required = 0
    var charge = 0
        private set

    fun begin(loop: VectorLoop, initial: Int, frameCost: Int) {
        cost = loop.cost
        required = frameCost
        charge = initial + loop.headerOffset
    }

    override fun advance(): Boolean {
        if (signals.pending) return false
        val next = meter.tryRegisterCheckpoint(charge + cost, required)
        if (next < 0) return false
        charge = next
        return true
    }
}

internal fun VectorBinding.Operation.execute(
    memory: MemoryInstance, start: Int, displacement: Int, counters: ExecutionCounters?,
): Boolean {
    if (counters != null) counters.rangeChecks++
    if (start.toUInt().toLong() + displacement + 16 > memory.byteSize) {
        counters?.reject(Rejection.Range)
        return false
    }
    kernel.run(memory.buffer, start)
    if (counters != null) {
        counters.operations++
        counters.vectorBytes += 48
    }
    return true
}

// Valid charges are bounded below by the negated source offset.
internal const val RANGE_EXIT = Int.MIN_VALUE

/** Keep the final update and compare in the register schedule for both exits. */
internal fun RegisterPlan.runVectorLoop(
    binding: VectorBinding.Loop, slots: IntArray, memory: MemoryInstance, signals: CheckpointSignals,
    checkpoints: Boolean, meter: ExecutionMeter?, initial: Int, owner: FunctionCounters?,
): Int {
    val loop = binding.region
    val start = slots[loop.pointer]
    val bound = if (loop.immediate) loop.limit else slots[loop.limit]
    val counters = signals.counters
    if (counters != null) counters.rangeChecks++
    val end = loop.checkedEnd(start, bound, binding.spec.displacement, memory.byteSize)
    if (end < 0) {
        counters?.reject(Rejection.Range)
        return RANGE_EXIT
    }
    val metered = meter?.vectorPoll
    metered?.begin(loop, initial, frameCost)
    val poll = if (!checkpoints) null else metered ?: signals
    val next = binding.kernel.run(memory.buffer, start, end, poll)
    check(next > start && next <= end && (next - start) % 16 == 0)
    val count = (next - start) / 16
    if (counters != null) {
        counters.loops++
        counters.iterations += count
        // The VM still runs the final seven source instructions (update, test and branch).
        counters.kernelInstructions += loop.cost.toLong() * count - 7
        checkNotNull(owner).backedges += count - 1
        counters.vectorBytes += binding.spec.traffic.toLong() * count
    }
    // The branch can still park. Its source map sees exactly the last completed store.
    slots[loop.pointer] = next - 16
    return if (!checkpoints || count == 1) initial else (metered?.charge ?: 0) - loop.headerOffset
}

/** Reference implementation for differential testing and hosts without vector intrinsics. */
@InternalKwasmApi
public val kotlinVectorLoops: VectorLoopCompiler = VectorLoopCompiler { spec ->
    when (spec) {
        is VectorCopy -> vectorLoop { bytes, p ->
            val x = p + spec.source
            val z = p + spec.output
            val low = bytes.readDoubleWord(x)
            val high = bytes.readDoubleWord(x + 8)
            bytes.writeDoubleWord(z, low)
            bytes.writeDoubleWord(z + 8, high)
        }
        is VectorFill -> vectorLoop { bytes, p ->
            bytes.writeDoubleWord(p + spec.output, spec.low)
            bytes.writeDoubleWord(p + spec.output + 8, spec.high)
        }
        is VectorKernelSpec -> vectorLoop { bytes, p ->
            val x = p + spec.left
            val y = p + spec.right
            val z = p + spec.output
            val a = combineI32(spec.operation.subOpcode, bytes.readWord(x), bytes.readWord(y))
            val b = combineI32(spec.operation.subOpcode, bytes.readWord(x + 4), bytes.readWord(y + 4))
            val c = combineI32(spec.operation.subOpcode, bytes.readWord(x + 8), bytes.readWord(y + 8))
            val d = combineI32(spec.operation.subOpcode, bytes.readWord(x + 12), bytes.readWord(y + 12))
            bytes.writeWord(z, a)
            bytes.writeWord(z + 4, b)
            bytes.writeWord(z + 8, c)
            bytes.writeWord(z + 12, d)
        }
    }
}

private inline fun vectorLoop(crossinline step: (ByteArray, Int) -> Unit): VectorLoopKernel =
    VectorLoopKernel { bytes, start, end, poll ->
        var p = start
        do {
            step(bytes, p)
            p += 16
        } while (p < end && poll?.advance() != false)
        p
    }

@Suppress("NOTHING_TO_INLINE")
internal inline fun combineI32(op: Int, x: Int, y: Int): Int = when (op) {
    0xae -> x + y
    0xb1 -> x - y
    else -> x * y
}

package io.heapy.kwasm.ir

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr

/** Optional store-local interrupt latch for a foreign loop that cannot call Kotlin cheaply.
 * request must be thread-safe, non-blocking and must never throw. */
@InternalKwasmApi
public fun interface VectorInterrupt {
    public fun request()
}

/** Only an unmetered poll may use a foreign interrupt latch. Reset it before sampling pending. */
@InternalKwasmApi
public interface VectorSignalPoll : VectorPoll {
    public val pending: Boolean
    public val interrupt: VectorInterrupt?
}

/** Called exactly once between consecutive iterations, never on the fallthrough edge. */
@InternalKwasmApi
public fun interface VectorPoll {
    public fun advance(): Boolean
}

/**
 * Trusted leaf. Return the next base after the last store. A false poll stops before
 * the branch, leaving its checkpoint and the final induction update to the VM.
 * The exclusive end is rounded up to whole vectors. Never retain memory or poll.
 */
@InternalKwasmApi
public fun interface VectorLoopKernel {
    public fun run(memory: ByteArray, start: Int, end: Int, poll: VectorPoll?): Int
}

@InternalKwasmApi
public sealed class VectorLoopSpec {
    public abstract val output: Int
    internal abstract val displacement: Int
    internal abstract val traffic: Int
}

@InternalKwasmApi
@ConsistentCopyVisibility
public data class VectorCopy internal constructor(public val source: Int, override val output: Int) : VectorLoopSpec() {
    internal override val displacement: Int get() = maxOf(source, output)
    internal override val traffic: Int get() = 32
}

@InternalKwasmApi
@ConsistentCopyVisibility
public data class VectorFill internal constructor(
    public val low: Long, public val high: Long, override val output: Int,
) : VectorLoopSpec() {
    internal override val displacement: Int get() = output
    internal override val traffic: Int get() = 16
}

@InternalKwasmApi
public fun interface VectorLoopCompiler {
    public fun compile(spec: VectorLoopSpec): VectorLoopKernel?
}

/**
 * The prefix below the loop and all locals except pointer are invariant. The
 * expression has no live results. All reads precede the store in each iteration.
 * The original rows after the store remain the exit map.
 */
internal data class VectorLoop(
    val pointer: Int,
    val pointerName: Int,
    val nextName: Int,
    val limit: Int,
    val immediate: Boolean,
    val headerOffset: Int,
    val cost: Int,
    val prefix: Int,
) {
    /** All arithmetic is widened before rounding or adding the displacement. */
    fun checkedEnd(start: Int, bound: Int, displacement: Int, size: Long): Int {
        val first = start.toUInt().toLong()
        val distance = bound.toUInt().toLong() - first
        val end = first + maxOf(1L, (distance + 15) / 16) * 16
        // Contiguous memory fits a signed Int. This also excludes wrapping i32.add.
        return if (end + displacement <= size && end <= Int.MAX_VALUE) end.toInt() else -1
    }
}

/** [i] indexes the first memory effect. The step follows [effects] source rows. */
internal fun ScalarGraph.vectorLoop(i: Int, effects: Int): VectorLoop? {
    val access = rows[i]
    val scope = access.scope
    val body = scope.body
    val update = i + effects
    val pc = 2 + effects
    if (recursive || scope.kind != ControlKind.Loop || scope.parameters != 0 || scope.results != 0 ||
        access.pc != 2 || body.size != pc + 7 || i < 2 || update + 2 >= rows.size
    ) return null
    val pointer = access.left
    val header = rows[i - 2]
    val step = rows[update]
    val tee = rows[update + 1]
    val branch = rows[update + 2]
    if (header.entry?.lastBackedge != update + 2 || branch.target?.address != i - 2 ||
        header.pc != 0 || header.scope !== scope || header.height != scope.base ||
        (i - 1..update + 2).any { rows[it].entry != null || rows[it].scope !== scope }
    ) return null
    if (body[0] != Instr.LocalGet(pointer) || effects != 1 && body[1] != Instr.LocalGet(pointer) ||
        body[pc] != Instr.LocalGet(pointer) || body[pc + 1] != Instr.I32Const(16) ||
        body[pc + 2].opcode != 0x6a || body[pc + 3] != Instr.LocalTee(pointer) ||
        body[pc + 5].opcode != 0x49 || body[pc + 6] != Instr.BrIf(0)
    ) return null
    if (step.operation != (0x6a or ScalarOp.IMMEDIATE) || step.left != pointer || step.right != 16 ||
        step.leftName != access.leftName || step.destination != pointer || step.omitted ||
        tee.pc != pc + 3 || !tee.omitted || branch.opcode != 0x49 || branch.operation and ScalarOp.BRANCH == 0 ||
        branch.left != pointer || branch.leftName != update + 1 || branch.after - header.offset != body.size
    ) return null
    val immediate = branch.operation and ScalarOp.IMMEDIATE != 0
    when (val bound = body[pc + 4]) {
        is Instr.I32Const -> if (!immediate || branch.right != bound.value) return null
        is Instr.LocalGet -> if (bound.index == pointer || !immediate && branch.right != bound.index) return null
        else -> return null
    }
    return VectorLoop(pointer, access.leftName, branch.leftName, branch.right, immediate, header.offset, body.size, scope.base)
}

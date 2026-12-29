package io.heapy.kwasm.compiler

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.ScalarFlow
import io.heapy.kwasm.ir.SsaBlock
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue

@InternalKwasmApi
public data class LoopPasses(
    public val induction: Boolean = true,
    public val invariants: Boolean = true,
    public val ranges: Boolean = true,
) {
    public companion object {
        public val None: LoopPasses = LoopPasses(induction = false, invariants = false, ranges = false)
    }
}

@InternalKwasmApi
public data class Induction(
    public val initial: SsaValue,
    public val step: Int,
    public val limit: SsaValue,
    public val comparison: Int,
)

/** Instruction indices refer to the unchanged block. Only the computation of a pure result can move. */
@InternalKwasmApi
public data class LoopSchedule(
    public val induction: Induction?,
    public val hoisted: List<Int>,
    public val extent: Long,
    public val guarded: Set<Int>,
    public val redundant: Set<Int>,
)

/**
 * The first whole-range proof covers a single latch with no alternate entry or call.
 * Keep the original CFG for the other loops. A preceding successful access can also
 * discharge a smaller access to the same SSA base within a straight-line block.
 */
@InternalKwasmApi
public fun ScalarFlow.optimizeLoops(passes: LoopPasses = LoopPasses()): Map<Int, LoopSchedule> {
    if (passes == LoopPasses.None) return emptyMap()
    return buildMap {
        for (loop in loops) {
            if (loop.members.size != 1) continue
            val header = blocks[loop.header]
            val back = header.successors.singleOrNull { it.backedge && it.target == header.index } ?: continue
            val stable = header.parameters.filterIndexed { i, value -> back.arguments[i] == value }.toSet()
            val induction = if (passes.induction) header.induction(stable) else null
            val hoisted = if (passes.invariants) header.invariants(stable) else emptyList()
            var extent = 0L
            val guarded = mutableSetOf<Int>()
            val redundant = mutableSetOf<Int>()
            if (passes.ranges) {
                val checked = mutableMapOf<SsaValue, Long>()
                for ((i, ins) in header.instructions.withIndex()) {
                    if (ins.accessWidth == 0) continue
                    val base = ins.inputs.first()
                    val end = ins.immediate + ins.accessWidth
                    if (end <= (checked[base] ?: 0L)) {
                        redundant += i
                    } else {
                        checked[base] = end
                        if (base == induction?.initial) {
                            extent = maxOf(extent, end)
                            guarded += i
                        }
                    }
                }
            }
            if (induction != null || hoisted.isNotEmpty() || redundant.isNotEmpty()) {
                put(header.index, LoopSchedule(induction, hoisted, extent, guarded, redundant))
            }
        }
    }
}

private fun SsaBlock.induction(stable: Set<SsaValue>): Induction? {
    val branch = instructions.lastOrNull() ?: return null
    if (branch.op != SsaOp.Branch || successors.first().target != index) return null
    val comparison = when (branch.opcode) {
        0x0d -> 0x47 // br_if on the updated counter tests it against zero.
        0x47, 0x49, 0x4b -> branch.opcode
        else -> return null
    }
    val next = branch.inputs.first()
    val limit = branch.inputs.getOrNull(1) ?: SsaValue(0, -1, ValType.I32)
    if (limit.name != 0 && limit !in stable) return null
    val update = instructions.firstOrNull { it.outputs.singleOrNull() == next } ?: return null
    if (update.op != SsaOp.Numeric || update.opcode !in 0x6a..0x6b) return null
    val (base, stride) = update.inputs
    if (stride.name != 0 || base.type != ValType.I32) return null
    val position = parameters.indexOf(base)
    if (position < 0 || successors.first().arguments[position] != next) return null
    val delta = if (update.opcode == 0x6a) stride.literal.toInt() else -stride.literal.toInt()
    if (delta == 0 || comparison == 0x49 && delta < 0 || comparison == 0x4b && delta > 0) return null
    return Induction(base, delta, limit, comparison)
}

private fun SsaBlock.invariants(stable: Set<SsaValue>): List<Int> = buildList {
    val known = stable.toMutableSet()
    for ((i, op) in instructions.withIndex()) {
        if (op.recovery != null || op.outputs.singleOrNull()?.type != ValType.I32) continue
        when (op.op) {
            SsaOp.Constant, SsaOp.Copy, SsaOp.Numeric, SsaOp.Match, SsaOp.Select -> Unit
            else -> continue
        }
        if (op.inputs.all { it.name == 0 || it in known }) {
            known += op.outputs.single()
            add(i)
        }
    }
}

package io.heapy.kwasm.ir

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.ValType

/** Evaluate non-trapping integer SSA operations with the VM's arithmetic semantics. */
@InternalKwasmApi
public fun SsaInstruction.foldInteger(values: Map<SsaValue, Long>): Long? {
    if (recovery != null || outputs.size != 1) return null
    if (op == SsaOp.Constant) return immediate
    if (op !in FOLDABLE) return null
    fun bits(i: Int): Long? = inputs[i].let { if (it.name == 0) it.literal else values[it] }
    val a = bits(0) ?: return null
    val b = if (inputs.size < 2) 0L else bits(1) ?: return null
    return when (op) {
        SsaOp.Copy -> a
        SsaOp.Select -> if ((bits(2) ?: return null).toInt() != 0) a else b
        SsaOp.Match -> compareI32(opcode, a.toInt() or (1 shl immediate.toInt()), (immediate shr 32).toInt()).toLong()
        SsaOp.Numeric -> if (inputs.first().type.integer() && outputs.first().type.integer()) {
            pureInteger(opcode, a, b)
        } else null
        else -> null
    }
}

private fun ValType.integer() = this == ValType.I32 || this == ValType.I64

private val FOLDABLE = setOf(SsaOp.Copy, SsaOp.Select, SsaOp.Match, SsaOp.Numeric)

/** Evaluator for a prevalidated, non-trapping integer row in a generated register program. */
@InternalKwasmApi
public fun pureInteger(opcode: Int, left: Long, right: Long): Long = when (opcode) {
    0x45, in 0x67..0x69, 0xc0, 0xc1 -> pureI32Unary(opcode, left.toInt()).toLong()
    in 0x46..0x4f, in 0x6a..0x78 -> pureI32Binary(opcode, left.toInt(), right.toInt()).toLong()
    else -> pureWideNumeric(opcode, left, right)
}

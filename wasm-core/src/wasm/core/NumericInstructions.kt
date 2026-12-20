package io.heapy.kwasm

import io.heapy.kwasm.binary.numericOperator
import io.heapy.kwasm.ir.pureI32Unary
import io.heapy.kwasm.ir.pureWideNumeric
import io.heapy.kwasm.ir.scalarTag

/** Keep common i32 operations in the caller's dispatch loop. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun execNumeric(opcode: Int, stack: RuntimeValueStack) {
    when (opcode) {
        0x45, in 0x67..0x69, 0xC0, 0xC1 -> stack.addLastI32(pureI32Unary(opcode, stack.removeLastI32()))
        in 0x46..0x4F, in 0x6A..0x78 -> {
            val right = stack.removeLastI32()
            stack.addLastI32(executeI32Binary(opcode, stack.removeLastI32(), right))
        }
        else -> execWideNumeric(opcode, stack)
    }
}

internal fun execWideNumeric(opcode: Int, stack: RuntimeValueStack) {
    val op = checkNotNull(numericOperator(opcode))
    val input = op.input.scalarTag
    val right = if (op.arity == 2) stack.removeLastNumericBits(input) else 0L
    val left = stack.removeLastNumericBits(input)
    val result = if (op.mayTrap) checkedWideNumeric(opcode, left, right) else pureWideNumeric(opcode, left, right)
    stack.addLastNumericBits(op.result.scalarTag, result)
}

internal fun checkedWideNumeric(opcode: Int, a: Long, b: Long): Long = when (opcode) {
    0x7F -> ldiv(a, b)
    0x80 -> udiv64(a, b)
    0x81 -> lrem(a, b)
    0x82 -> lurem(a, b)
    0xA8 -> truncF32ToI32S(Float.fromBits(a.toInt())).toLong()
    0xA9 -> truncF32ToI32U(Float.fromBits(a.toInt())).toLong()
    0xAA -> truncF64ToI32S(Double.fromBits(a)).toLong()
    0xAB -> truncF64ToI32U(Double.fromBits(a)).toLong()
    0xAE -> truncF32ToI64S(Float.fromBits(a.toInt()))
    0xAF -> truncF32ToI64U(Float.fromBits(a.toInt()))
    0xB0 -> truncF64ToI64S(Double.fromBits(a))
    0xB1 -> truncF64ToI64U(Double.fromBits(a))
    else -> error("invalid trapping opcode 0x${opcode.toString(16)}")
}

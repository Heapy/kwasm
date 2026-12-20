package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator

/** All i32 -> i32 and (i32, i32) -> i32 scalar signatures, including trapping operators. */
internal val Instr.Numeric.i32Arity: Int get() = if (input == ValType.I32 && result == ValType.I32) arity else 0

internal fun Int.i32Arity(): Int = numericOperator(this)?.i32Arity ?: 0

/** Constant evaluation and register execution share the same nontrapping semantics. */
internal fun pureI32Unary(opcode: Int, value: Int): Int = when (opcode) {
    0x45 -> if (value == 0) 1 else 0
    0x67 -> value.countLeadingZeroBits()
    0x68 -> value.countTrailingZeroBits()
    0x69 -> value.countOneBits()
    0xC0 -> value.toByte().toInt()
    0xC1 -> value.toShort().toInt()
    else -> error("opcode 0x${opcode.toString(16)} is not a pure i32 unary operation")
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun pureI32Binary(opcode: Int, left: Int, right: Int): Int = when (opcode) {
    0x6A -> left + right
    0x6B -> left - right
    0x6C -> left * right
    0x71 -> left and right
    0x72 -> left or right
    0x73 -> left xor right
    0x74 -> left shl (right and 31)
    0x75 -> left shr (right and 31)
    0x76 -> left ushr (right and 31)
    0x77 -> left.rotateLeft(right)
    0x78 -> left.rotateRight(right)
    else -> compareI32(opcode, left, right)
}

internal fun compareI32(opcode: Int, left: Int, right: Int): Int = when (opcode) {
    0x46 -> if (left == right) 1 else 0
    0x47 -> if (left != right) 1 else 0
    0x48 -> if (left < right) 1 else 0
    0x49 -> if (left.toUInt() < right.toUInt()) 1 else 0
    0x4A -> if (left > right) 1 else 0
    0x4B -> if (left.toUInt() > right.toUInt()) 1 else 0
    0x4C -> if (left <= right) 1 else 0
    0x4D -> if (left.toUInt() <= right.toUInt()) 1 else 0
    0x4E -> if (left >= right) 1 else 0
    0x4F -> if (left.toUInt() >= right.toUInt()) 1 else 0
    else -> error("opcode 0x${opcode.toString(16)} is not an i32 binary operation")
}

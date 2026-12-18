package io.heapy.kwasm

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** Keep common i32 operations in the caller's dispatch loop. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun execNumeric(opcode: Int, stack: RuntimeValueStack) {
    when (opcode) {
        0x45 -> stack.addLastI32(if (stack.removeLastI32() == 0) 1 else 0)
        0x67 -> stack.addLastI32(clz32(stack.removeLastI32()))
        0x68 -> stack.addLastI32(ctz32(stack.removeLastI32()))
        0x69 -> stack.addLastI32(popcnt32(stack.removeLastI32()))
        in 0x46..0x4F, in 0x6A..0x78 -> {
            val right = stack.removeLastI32()
            stack.addLastI32(executeI32Binary(opcode, stack.removeLastI32(), right))
        }
        else -> execWideNumeric(opcode, stack)
    }
}

private fun execWideNumeric(opcode: Int, stack: RuntimeValueStack) {
    when (opcode) {
        0x50 -> stack.addLastI32(if (stack.removeLastI64() == 0L) 1 else 0)
        0x51 -> stack.compareI64 { a, b -> a == b }
        0x52 -> stack.compareI64 { a, b -> a != b }
        0x53 -> stack.compareI64 { a, b -> a < b }
        0x54 -> stack.compareI64 { a, b -> a.toULong() < b.toULong() }
        0x55 -> stack.compareI64 { a, b -> a > b }
        0x56 -> stack.compareI64 { a, b -> a.toULong() > b.toULong() }
        0x57 -> stack.compareI64 { a, b -> a <= b }
        0x58 -> stack.compareI64 { a, b -> a.toULong() <= b.toULong() }
        0x59 -> stack.compareI64 { a, b -> a >= b }
        0x5A -> stack.compareI64 { a, b -> a.toULong() >= b.toULong() }
        0x5B -> stack.compareF32 { a, b -> a == b }
        0x5C -> stack.compareF32 { a, b -> a != b }
        0x5D -> stack.compareF32 { a, b -> a < b }
        0x5E -> stack.compareF32 { a, b -> a > b }
        0x5F -> stack.compareF32 { a, b -> a <= b }
        0x60 -> stack.compareF32 { a, b -> a >= b }
        0x61 -> stack.compareF64 { a, b -> a == b }
        0x62 -> stack.compareF64 { a, b -> a != b }
        0x63 -> stack.compareF64 { a, b -> a < b }
        0x64 -> stack.compareF64 { a, b -> a > b }
        0x65 -> stack.compareF64 { a, b -> a <= b }
        0x66 -> stack.compareF64 { a, b -> a >= b }
        0x79 -> stack.addLastI64(clz64(stack.removeLastI64()))
        0x7A -> stack.addLastI64(ctz64(stack.removeLastI64()))
        0x7B -> stack.addLastI64(popcnt64(stack.removeLastI64()))
        0x7C -> stack.binaryI64 { a, b -> a + b }
        0x7D -> stack.binaryI64 { a, b -> a - b }
        0x7E -> stack.binaryI64 { a, b -> a * b }
        0x7F -> stack.binaryI64 { a, b -> ldiv(a, b) }
        0x80 -> stack.binaryI64 { a, b -> udiv64(a, b) }
        0x81 -> stack.binaryI64 { a, b -> lrem(a, b) }
        0x82 -> stack.binaryI64 { a, b -> lurem(a, b) }
        0x83 -> stack.binaryI64 { a, b -> a and b }
        0x84 -> stack.binaryI64 { a, b -> a or b }
        0x85 -> stack.binaryI64 { a, b -> a xor b }
        0x86 -> stack.binaryI64 { a, b -> lshl(a, b) }
        0x87 -> stack.binaryI64 { a, b -> lshr(a, b) }
        0x88 -> stack.binaryI64 { a, b -> lushr(a, b) }
        0x89 -> stack.binaryI64 { a, b -> lrotl(a, b) }
        0x8A -> stack.binaryI64 { a, b -> lrotr(a, b) }
        0x8B -> stack.addLastF32(Float.fromBits(stack.removeLastF32().toRawBits() and Int.MAX_VALUE))
        0x8C -> stack.addLastF32(-stack.removeLastF32())
        0x8D -> stack.addLastF32(quietNaN(ceil(stack.removeLastF32())))
        0x8E -> stack.addLastF32(quietNaN(floor(stack.removeLastF32())))
        0x8F -> stack.addLastF32(truncF(stack.removeLastF32()))
        0x90 -> stack.addLastF32(roundNearest(stack.removeLastF32()))
        0x91 -> stack.addLastF32(sqrt(stack.removeLastF32()))
        0x92 -> stack.binaryF32 { a, b -> a + b }
        0x93 -> stack.binaryF32 { a, b -> a - b }
        0x94 -> stack.binaryF32 { a, b -> a * b }
        0x95 -> stack.binaryF32 { a, b -> a / b }
        0x96 -> stack.binaryF32 { a, b -> fmin(a, b) }
        0x97 -> stack.binaryF32 { a, b -> fmax(a, b) }
        0x98 -> stack.binaryF32 { a, b -> copysign(a, b) }
        0x99 -> stack.addLastF64(Double.fromBits(stack.removeLastF64().toRawBits() and Long.MAX_VALUE))
        0x9A -> stack.addLastF64(-stack.removeLastF64())
        0x9B -> stack.addLastF64(quietNaN(ceil(stack.removeLastF64())))
        0x9C -> stack.addLastF64(quietNaN(floor(stack.removeLastF64())))
        0x9D -> stack.addLastF64(truncF(stack.removeLastF64()))
        0x9E -> stack.addLastF64(roundNearestDouble(stack.removeLastF64()))
        0x9F -> stack.addLastF64(sqrt(stack.removeLastF64()))
        0xA0 -> stack.binaryF64 { a, b -> a + b }
        0xA1 -> stack.binaryF64 { a, b -> a - b }
        0xA2 -> stack.binaryF64 { a, b -> a * b }
        0xA3 -> stack.binaryF64 { a, b -> a / b }
        0xA4 -> stack.binaryF64 { a, b -> fmin(a, b) }
        0xA5 -> stack.binaryF64 { a, b -> fmax(a, b) }
        0xA6 -> stack.binaryF64 { a, b -> copysign(a, b) }
        0xA7 -> stack.addLastI32(stack.removeLastI64().toInt())
        0xA8 -> stack.addLastI32(truncF32ToI32S(stack.removeLastF32()))
        0xA9 -> stack.addLastI32(truncF32ToI32U(stack.removeLastF32()))
        0xAA -> stack.addLastI32(truncF64ToI32S(stack.removeLastF64()))
        0xAB -> stack.addLastI32(truncF64ToI32U(stack.removeLastF64()))
        0xAC -> stack.addLastI64(stack.removeLastI32().toLong())
        0xAD -> stack.addLastI64(stack.removeLastI32().toLong() and 0xFFFFFFFFL)
        0xAE -> stack.addLastI64(truncF32ToI64S(stack.removeLastF32()))
        0xAF -> stack.addLastI64(truncF32ToI64U(stack.removeLastF32()))
        0xB0 -> stack.addLastI64(truncF64ToI64S(stack.removeLastF64()))
        0xB1 -> stack.addLastI64(truncF64ToI64U(stack.removeLastF64()))
        0xB2 -> stack.addLastF32(stack.removeLastI32().toFloat())
        0xB3 -> stack.addLastF32(stack.removeLastI32().toUInt().toFloat())
        0xB4 -> stack.addLastF32(stack.removeLastI64().toFloat())
        0xB5 -> stack.addLastF32(unsignedLongBitsToFloat(stack.removeLastI64()))
        0xB6 -> stack.addLastF32(stack.removeLastF64().toFloat())
        0xB7 -> stack.addLastF64(stack.removeLastI32().toDouble())
        0xB8 -> stack.addLastF64(stack.removeLastI32().toUInt().toDouble())
        0xB9 -> stack.addLastF64(stack.removeLastI64().toDouble())
        0xBA -> stack.addLastF64(stack.removeLastI64().toULong().toDouble())
        0xBB -> stack.addLastF64(stack.removeLastF32().toDouble())
        0xBC -> stack.addLastI32(stack.removeLastF32().toRawBits())
        0xBD -> stack.addLastI64(stack.removeLastF64().toRawBits())
        0xBE -> stack.addLastF32(Float.fromBits(stack.removeLastI32()))
        0xBF -> stack.addLastF64(Double.fromBits(stack.removeLastI64()))
        0xC0 -> stack.addLastI32(stack.removeLastI32().toByte().toInt())
        0xC1 -> stack.addLastI32(stack.removeLastI32().toShort().toInt())
        0xC2 -> stack.addLastI64(stack.removeLastI64().toByte().toLong())
        0xC3 -> stack.addLastI64(stack.removeLastI64().toShort().toLong())
        0xC4 -> stack.addLastI64(stack.removeLastI64().toInt().toLong())
        else -> execTruncSat(opcode, stack)
    }
}

internal fun execTruncSat(opcode: Int, stack: RuntimeValueStack) {
    when (opcode) {
        0x00_FC -> stack.addLastI32(truncSatF32ToI32S(stack.removeLastF32()))
        0x01_FC -> stack.addLastI32(truncSatF32ToI32U(stack.removeLastF32()))
        0x02_FC -> stack.addLastI32(truncSatF64ToI32S(stack.removeLastF64()))
        0x03_FC -> stack.addLastI32(truncSatF64ToI32U(stack.removeLastF64()))
        0x04_FC -> stack.addLastI64(truncSatF32ToI64S(stack.removeLastF32()))
        0x05_FC -> stack.addLastI64(truncSatF32ToI64U(stack.removeLastF32()))
        0x06_FC -> stack.addLastI64(truncSatF64ToI64S(stack.removeLastF64()))
        0x07_FC -> stack.addLastI64(truncSatF64ToI64U(stack.removeLastF64()))
        else -> error("invalid numeric opcode 0x${opcode.toString(16)}")
    }
}

private inline fun RuntimeValueStack.compareI64(op: (Long, Long) -> Boolean) {
    val right = removeLastI64()
    addLastI32(if (op(removeLastI64(), right)) 1 else 0)
}

private inline fun RuntimeValueStack.compareF32(op: (Float, Float) -> Boolean) {
    val right = removeLastF32()
    addLastI32(if (op(removeLastF32(), right)) 1 else 0)
}

private inline fun RuntimeValueStack.compareF64(op: (Double, Double) -> Boolean) {
    val right = removeLastF64()
    addLastI32(if (op(removeLastF64(), right)) 1 else 0)
}

private inline fun RuntimeValueStack.binaryI64(op: (Long, Long) -> Long) {
    val right = removeLastI64()
    addLastI64(op(removeLastI64(), right))
}

private inline fun RuntimeValueStack.binaryF32(op: (Float, Float) -> Float) {
    val right = removeLastF32()
    addLastF32(op(removeLastF32(), right))
}

private inline fun RuntimeValueStack.binaryF64(op: (Double, Double) -> Double) {
    val right = removeLastF64()
    addLastF64(op(removeLastF64(), right))
}

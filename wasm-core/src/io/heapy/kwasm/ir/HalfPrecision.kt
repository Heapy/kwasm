package io.heapy.kwasm.ir

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.sqrt
import kotlin.math.truncate

/** Extend the low 16 bits. Arithmetic conversions choose a canonical NaN. */
internal fun halfFloat(raw: Int): Float {
    val sign = (raw and 0x8000) shl 16
    val exponent = (raw ushr 10) and 31
    val fraction = raw and 1023
    val magnitude = when (exponent) {
        0 -> if (fraction == 0) 0 else {
            val shift = fraction.countLeadingZeroBits() - 21
            ((113 - shift) shl 23) or ((fraction shl (shift + 13)) and 0x7fffff)
        }
        31 -> if (fraction == 0) 0x7f800000 else return Float.fromBits(0x7fc00000)
        else -> ((exponent + 112) shl 23) or (fraction shl 13)
    }
    return Float.fromBits(sign or magnitude)
}

/** Round binary64 directly to binary16, including halfway cases at zero and overflow. */
internal fun halfBits(value: Double): Int {
    val raw = value.toRawBits()
    val sign = (raw ushr 48).toInt() and 0x8000
    val exponent = ((raw ushr 52).toInt() and 2047) - 1023
    if (exponent > 15) return if (value.isNaN()) 0x7e00 else sign or 0x7c00
    if (exponent < -25) return sign
    val mantissa = (raw and 0x000f_ffff_ffff_ffffL) or (1L shl 52)
    val shift = 42 + maxOf(0, -14 - exponent)
    val kept = mantissa ushr shift
    val bias = (1L shl (shift - 1)) - 1 + (kept and 1L)
    val rounded = ((mantissa + bias) ushr shift).toInt()
    return sign or ((maxOf(0, exponent + 14) shl 10) + rounded)
}

internal fun halfPrecision(op: Int, upper: Boolean, a0: Long, a1: Long, b: Long, c: Long): Long {
    val a = if (upper) a1 else a0
    return when (op) {
        0x130 -> a and 0x7fff_7fff_7fff_7fffL
        0x131 -> a xor 0x8000_8000_8000_8000uL.toLong()
        0x147 -> packed(16) { halfBits(signedLane(a, 16, it).toDouble()).toLong() }
        0x148 -> packed(16) { halfBits(lane(a, 16, it).toDouble()).toLong() }
        0x149 -> if (upper) 0L else packed(16) {
            halfBits(Float.fromBits(lane(if (it < 2) a0 else a1, 32, it).toInt()).toDouble()).toLong()
        }
        0x14a -> if (upper) 0L else {
            halfBits(Double.fromBits(a0)).toLong() or (halfBits(Double.fromBits(a1)).toLong() shl 16)
        }
        0x14b -> packed(32) {
            halfFloat(lane(a0, 16, it + if (upper) 2 else 0).toInt()).toRawBits().toLong()
        }
        else -> packed(16) {
            halfLane(op, lane(a, 16, it).toInt(), lane(b, 16, it).toInt(), lane(c, 16, it).toInt()).toLong()
        }
    }
}

private fun halfLane(op: Int, a: Int, b: Int, c: Int): Int {
    val x = halfFloat(a).toDouble()
    val y = halfFloat(b).toDouble()
    return when (op) {
        0x132 -> halfBits(sqrt(x))
        0x133 -> halfBits(ceil(x))
        0x134 -> halfBits(floor(x))
        0x135 -> halfBits(truncate(x))
        0x136 -> halfBits(round(x))
        0x137 -> if (x == y) -1 else 0
        0x138 -> if (x != y) -1 else 0
        0x139 -> if (x < y) -1 else 0
        0x13a -> if (x > y) -1 else 0
        0x13b -> if (x <= y) -1 else 0
        0x13c -> if (x >= y) -1 else 0
        0x13d -> halfBits(x + y)
        0x13e -> halfBits(x - y)
        0x13f -> halfBits(x * y)
        0x140 -> halfBits(x / y)
        0x141 -> if (x == y) a or b else halfBits(minOf(x, y))
        0x142 -> if (x == y) a and b else halfBits(maxOf(x, y))
        0x143 -> if (x > y) b else a
        0x144 -> if (x < y) b else a
        0x145 -> x.toInt().coerceIn(-32768, 32767)
        0x146 -> x.toInt().coerceIn(0, 65535)
        // The product has at most 22 significant bits. Keep it exact until
        // the add, including when a near-cancellation leaves a subnormal.
        0x14e -> halfBits(x * y + halfFloat(c))
        0x14f -> halfBits(-x * y + halfFloat(c))
        else -> error("invalid binary16 opcode $op")
    }
}

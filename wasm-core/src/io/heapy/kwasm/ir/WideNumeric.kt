package io.heapy.kwasm.ir

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

private inline val Long.f32: Float get() = Float.fromBits(toInt())
private inline val Long.f64: Double get() = Double.fromBits(this)

/** Rounding, arithmetic, min/max, demotion and promotion can choose a NaN payload. */
internal fun mayChooseNaN(opcode: Int): Boolean =
    opcode in 0x8D..0x97 || opcode in 0x9B..0xA5 || opcode == 0xB6 || opcode == 0xBB

/** Pure scalar math shared by constant evaluation, single stepping and register execution. */
internal fun pureWideNumeric(opcode: Int, a: Long, b: Long): Long = when (opcode) {
    0x50 -> if (a == 0L) 1L else 0L
    0x51 -> if (a == b) 1L else 0L
    0x52 -> if (a != b) 1L else 0L
    0x53 -> if (a < b) 1L else 0L
    0x54 -> if (a.toULong() < b.toULong()) 1L else 0L
    0x55 -> if (a > b) 1L else 0L
    0x56 -> if (a.toULong() > b.toULong()) 1L else 0L
    0x57 -> if (a <= b) 1L else 0L
    0x58 -> if (a.toULong() <= b.toULong()) 1L else 0L
    0x59 -> if (a >= b) 1L else 0L
    0x5A -> if (a.toULong() >= b.toULong()) 1L else 0L
    0x5B -> if (a.f32 == b.f32) 1L else 0L
    0x5C -> if (a.f32 != b.f32) 1L else 0L
    0x5D -> if (a.f32 < b.f32) 1L else 0L
    0x5E -> if (a.f32 > b.f32) 1L else 0L
    0x5F -> if (a.f32 <= b.f32) 1L else 0L
    0x60 -> if (a.f32 >= b.f32) 1L else 0L
    0x61 -> if (a.f64 == b.f64) 1L else 0L
    0x62 -> if (a.f64 != b.f64) 1L else 0L
    0x63 -> if (a.f64 < b.f64) 1L else 0L
    0x64 -> if (a.f64 > b.f64) 1L else 0L
    0x65 -> if (a.f64 <= b.f64) 1L else 0L
    0x66 -> if (a.f64 >= b.f64) 1L else 0L
    0x79 -> a.countLeadingZeroBits().toLong()
    0x7A -> a.countTrailingZeroBits().toLong()
    0x7B -> a.countOneBits().toLong()
    0x7C -> a + b
    0x7D -> a - b
    0x7E -> a * b
    0x83 -> a and b
    0x84 -> a or b
    0x85 -> a xor b
    0x86 -> a shl (b.toInt() and 63)
    0x87 -> a shr (b.toInt() and 63)
    0x88 -> a ushr (b.toInt() and 63)
    0x89 -> a.rotateLeft(b.toInt())
    0x8A -> a.rotateRight(b.toInt())
    0x8B -> a and Int.MAX_VALUE.toLong()
    0x8C -> (a.toInt() xor Int.MIN_VALUE).toLong()
    0x8D -> quietNaN(ceil(a.f32)).toRawBits().toLong()
    0x8E -> quietNaN(floor(a.f32)).toRawBits().toLong()
    0x8F -> truncF(a.f32).toRawBits().toLong()
    0x90 -> roundNearest(a.f32).toRawBits().toLong()
    0x91 -> sqrt(a.f32).toRawBits().toLong()
    0x92 -> (a.f32 + b.f32).toRawBits().toLong()
    0x93 -> (a.f32 - b.f32).toRawBits().toLong()
    0x94 -> (a.f32 * b.f32).toRawBits().toLong()
    0x95 -> (a.f32 / b.f32).toRawBits().toLong()
    0x96 -> fmin(a.f32, b.f32).toRawBits().toLong()
    0x97 -> fmax(a.f32, b.f32).toRawBits().toLong()
    0x98 -> copysign(a.f32, b.f32).toRawBits().toLong()
    0x99 -> a and Long.MAX_VALUE
    0x9A -> a xor Long.MIN_VALUE
    0x9B -> quietNaN(ceil(a.f64)).toRawBits()
    0x9C -> quietNaN(floor(a.f64)).toRawBits()
    0x9D -> truncF(a.f64).toRawBits()
    0x9E -> roundNearestDouble(a.f64).toRawBits()
    0x9F -> sqrt(a.f64).toRawBits()
    0xA0 -> (a.f64 + b.f64).toRawBits()
    0xA1 -> (a.f64 - b.f64).toRawBits()
    0xA2 -> (a.f64 * b.f64).toRawBits()
    0xA3 -> (a.f64 / b.f64).toRawBits()
    0xA4 -> fmin(a.f64, b.f64).toRawBits()
    0xA5 -> fmax(a.f64, b.f64).toRawBits()
    0xA6 -> copysign(a.f64, b.f64).toRawBits()
    0xAD -> a.toInt().toLong() and 0xFFFFFFFFL
    0xB2 -> a.toInt().toFloat().toRawBits().toLong()
    0xB3 -> a.toInt().toUInt().toFloat().toRawBits().toLong()
    0xB4 -> a.toFloat().toRawBits().toLong()
    0xB5 -> unsignedLongBitsToFloat(a).toRawBits().toLong()
    0xB6 -> a.f64.toFloat().toRawBits().toLong()
    0xB7 -> a.toInt().toDouble().toRawBits()
    0xB8 -> a.toInt().toUInt().toDouble().toRawBits()
    0xB9 -> a.toDouble().toRawBits()
    0xBA -> a.toULong().toDouble().toRawBits()
    0xBB -> a.f32.toDouble().toRawBits()
    0xA7, 0xAC, 0xBC, 0xBE -> a.toInt().toLong()
    0xBD, 0xBF -> a
    0xC2 -> a.toByte().toLong()
    0xC3 -> a.toShort().toLong()
    0xC4 -> a.toInt().toLong()
    else -> if (opcode and 255 == 0xfc) extendedNumeric(opcode, a, b)
        else error("invalid pure numeric opcode 0x${opcode.toString(16)}")
}

// Keep the main dispatch dense. FC-prefixed opcodes are spaced 256 values apart.
private fun extendedNumeric(opcode: Int, a: Long, b: Long): Long = when (opcode ushr 8) {
    0 -> truncSatF32ToI32S(a.f32).toLong()
    1 -> truncSatF32ToI32U(a.f32).toLong()
    2 -> truncSatF64ToI32S(a.f64).toLong()
    3 -> truncSatF64ToI32U(a.f64).toLong()
    4 -> truncSatF32ToI64S(a.f32)
    5 -> truncSatF32ToI64U(a.f32)
    6 -> truncSatF64ToI64S(a.f64)
    7 -> truncSatF64ToI64U(a.f64)
    in 0x80..0xbb -> directedNumeric((opcode ushr 8) - 0x80, a, b)
    else -> error("invalid pure numeric opcode 0x${opcode.toString(16)}")
}

/** Round to nearest, ties to even (IEEE 754 default). */
internal fun roundNearest(a: Float): Float {
    if (a.isNaN()) return quietNaN(a)
    if (a.isInfinite()) return a
    val r = rintTiesToEven(a.toDouble())  // ties-to-even
    val result = r.toFloat()
    return if (result == 0f) copysign(0f, a) else result
}

internal fun roundNearestDouble(a: Double): Double {
    if (a.isNaN()) return quietNaN(a)
    if (a.isInfinite()) return a
    val result = rintTiesToEven(a)
    return if (result == 0.0) copysign(0.0, a) else result
}

/** Round half to even, matching IEEE-754 roundTiesToEven. */
private fun rintTiesToEven(x: Double): Double {
    if (x.isNaN() || x.isInfinite()) return x
    val floor = kotlin.math.floor(x)
    val diff = x - floor
    return when {
        diff < 0.5 -> floor
        diff > 0.5 -> floor + 1.0
        else -> {
            // exact tie: round to even
            val asLong = floor.toLong()
            if (asLong % 2L == 0L) floor else floor + 1.0
        }
    }
}

/** Truncate toward zero (matches wasm trunc op). */
internal fun truncF(a: Float): Float {
    if (a.isNaN()) return quietNaN(a)
    if (a.isInfinite()) return a
    return if (a >= 0) kotlin.math.floor(a) else kotlin.math.ceil(a)
}

internal fun truncF(a: Double): Double {
    if (a.isNaN()) return quietNaN(a)
    if (a.isInfinite()) return a
    return if (a >= 0) kotlin.math.floor(a) else kotlin.math.ceil(a)
}

private fun quietNaN(value: Float): Float =
    if (value.isNaN()) Float.fromBits(value.toRawBits() or 0x00400000) else value

private fun quietNaN(value: Double): Double =
    if (value.isNaN()) {
        Double.fromBits(value.toRawBits() or 0x0008000000000000L)
    } else {
        value
    }

internal fun copysign(a: Float, b: Float): Float {
    val signBit = b.toRawBits() and Int.MIN_VALUE
    return Float.fromBits((a.toRawBits() and 0x7FFFFFFF) or signBit)
}

internal fun copysign(a: Double, b: Double): Double {
    val signBit = b.toRawBits() and Long.MIN_VALUE
    return Double.fromBits((a.toRawBits() and 0x7FFFFFFFFFFFFFFFL) or signBit)
}

/** At equal zero, min takes the negative sign and max takes the positive sign. */
internal fun fmin(a: Float, b: Float): Float {
    if (a.isNaN() || b.isNaN()) return Float.NaN
    if (a == 0f && b == 0f) {
        return if (copysign(1f, a) < 0 || copysign(1f, b) < 0) -0f else 0f
    }
    return if (a < b) a else b
}

internal fun fmax(a: Float, b: Float): Float {
    if (a.isNaN() || b.isNaN()) return Float.NaN
    if (a == 0f && b == 0f) {
        return if (copysign(1f, a) > 0 || copysign(1f, b) > 0) 0f else -0f
    }
    return if (a > b) a else b
}

internal fun fmin(a: Double, b: Double): Double {
    if (a.isNaN() || b.isNaN()) return Double.NaN
    if (a == 0.0 && b == 0.0) {
        return if (copysign(1.0, a) < 0 || copysign(1.0, b) < 0) -0.0 else 0.0
    }
    return if (a < b) a else b
}

internal fun fmax(a: Double, b: Double): Double {
    if (a.isNaN() || b.isNaN()) return Double.NaN
    if (a == 0.0 && b == 0.0) {
        return if (copysign(1.0, a) > 0 || copysign(1.0, b) > 0) 0.0 else -0.0
    }
    return if (a > b) a else b
}

/**
 * Correctly rounded unsigned i64-to-f32 conversion without an intermediate
 * Double. The intermediate used by [ULong.toFloat] can double-round values
 * near a Float tie on some Kotlin targets.
 */
internal fun unsignedLongBitsToFloat(value: Long): Float =
    if (value >= 0L) {
        value.toFloat()
    } else {
        // Shift into the signed domain while retaining a sticky low bit, then
        // scale by two (which is exact for every finite binary float).
        ((value ushr 1) or (value and 1L)).toFloat() * 2f
    }

private fun truncSatF32ToI32S(value: Float): Int = when {
    value.isNaN() -> 0
    value <= Int.MIN_VALUE.toFloat() -> Int.MIN_VALUE
    value >= 2_147_483_648f -> Int.MAX_VALUE
    else -> value.toInt()
}

private fun truncSatF32ToI32U(value: Float): Int = when {
    value.isNaN() || value <= 0f -> 0
    value >= TWO_POW_32_F -> -1
    else -> value.toLong().toInt()
}

internal fun truncSatF64ToI32S(value: Double): Int = when {
    value.isNaN() -> 0
    value <= Int.MIN_VALUE.toDouble() -> Int.MIN_VALUE
    value >= 2_147_483_648.0 -> Int.MAX_VALUE
    else -> value.toInt()
}

internal fun truncSatF64ToI32U(value: Double): Int = when {
    value.isNaN() || value <= 0.0 -> 0
    value >= TWO_POW_32 -> -1
    else -> value.toLong().toInt()
}

private fun truncSatF32ToI64S(value: Float): Long = when {
    value.isNaN() -> 0L
    value <= Long.MIN_VALUE.toFloat() -> Long.MIN_VALUE
    value >= TWO_POW_63_F -> Long.MAX_VALUE
    else -> value.toLong()
}

private fun truncSatF32ToI64U(value: Float): Long = when {
    value.isNaN() || value <= 0f -> 0L
    value >= TWO_POW_64_F -> -1L
    else -> unsignedFloatToLongBits(value.toDouble())
}

internal fun truncSatF64ToI64S(value: Double): Long = when {
    value.isNaN() -> 0L
    value <= Long.MIN_VALUE.toDouble() -> Long.MIN_VALUE
    value >= TWO_POW_63 -> Long.MAX_VALUE
    else -> value.toLong()
}

internal fun truncSatF64ToI64U(value: Double): Long = when {
    value.isNaN() || value <= 0.0 -> 0L
    value >= TWO_POW_64 -> -1L
    else -> unsignedFloatToLongBits(value)
}

internal fun unsignedFloatToLongBits(value: Double): Long =
    if (value < TWO_POW_63) {
        value.toLong()
    } else {
        ((value - TWO_POW_63).toLong() or Long.MIN_VALUE)
    }

internal const val TWO_POW_32: Double = 4_294_967_296.0
internal const val TWO_POW_63: Double = 9_223_372_036_854_775_808.0
internal const val TWO_POW_64: Double = 18_446_744_073_709_551_616.0
internal const val TWO_POW_32_F: Float = 4_294_967_296f
internal const val TWO_POW_63_F: Float = 9_223_372_036_854_775_808f
internal const val TWO_POW_64_F: Float = 18_446_744_073_709_551_616f

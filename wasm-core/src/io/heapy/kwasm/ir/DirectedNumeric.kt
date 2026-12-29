package io.heapy.kwasm.ir

import kotlin.math.abs
import kotlin.math.sqrt

private const val CEIL = 0
private const val FLOOR = 1

/**
 * No host rounding-mode changes. For arithmetic, determine on which side
 * of the exact result the host rounded and move at most one representable step.
 */
internal fun directedNumeric(index: Int, a: Long, b: Long): Long {
    val mode = index / 20
    val operation = index % 20
    val single = operation % 10 < 5
    if (operation >= 10) {
        return when (operation) {
            14 -> {
                val x = Double.fromBits(a)
                val nearest = x.toFloat().toDouble()
                if (x.isNaN()) 0x7fc00000L
                else adjust(nearest, true, mode, abs(x).compareTo(abs(nearest)))
            }
            19 -> {
                val x = Float.fromBits(a.toInt())
                if (x.isNaN()) 0x7ff8000000000000L else x.toDouble().toRawBits()
            }
            else -> integerToFloat(a, operation % 5, single, mode)
        }
    }

    val x = if (single) Float.fromBits(a.toInt()).toDouble() else Double.fromBits(a)
    val rhs = if (single) Float.fromBits(b.toInt()).toDouble() else Double.fromBits(b)
    val op = operation % 5
    val y = if (op == 2) -rhs else rhs
    val host = when (op) {
        0 -> sqrt(x)
        1, 2 -> x + y
        3 -> x * y
        else -> x / y
    }
    if (host.isNaN()) return if (single) 0x7fc00000L else 0x7ff8000000000000L
    val nearest = if (single) host.toFloat().toDouble() else host
    if (op in 1..2 && nearest == 0.0) {
        // The proposal orders -0 below +0 for exact sums and differences.
        return bits(if (mode == FLOOR) -0.0 else 0.0, single)
    }
    if (!x.isFinite() || (op != 0 && !y.isFinite()) || (op == 4 && y == 0.0)) return bits(nearest, single)
    val direction = when {
        !nearest.isFinite() -> -1
        op == 0 -> -compareProduct(nearest, nearest, x)
        op == 3 -> compareProduct(x, y, nearest)
        op == 4 -> -compareProduct(nearest, y, x)
        host != nearest -> abs(host).compareTo(abs(nearest))
        else -> {
            // FastTwoSum, with the larger term first. The residual is exact
            // even if the addends are many orders of magnitude apart.
            val error = if (abs(x) >= abs(y)) y - (host - x) else x - (host - y)
            when {
                error == 0.0 -> 0
                (host < 0.0) == (error < 0.0) -> 1
                else -> -1
            }
        }
    }
    return adjust(nearest, single, mode, direction)
}

private fun bits(value: Double, single: Boolean): Long =
    if (single) value.toFloat().toRawBits().toLong() else value.toRawBits()

private fun awayFromZero(mode: Int, negative: Boolean): Boolean =
    if (negative) mode == FLOOR else mode == CEIL

// direction compares |exact| with |nearest|. The sign bit stays in place,
// including when adjusting infinity down or signed zero up in magnitude.
private fun adjust(nearest: Double, single: Boolean, mode: Int, direction: Int): Long {
    val raw = bits(nearest, single)
    if (direction == 0) return raw
    val away = awayFromZero(mode, raw < 0)
    return when {
        away && direction > 0 -> raw + 1
        !away && direction < 0 -> raw - 1
        else -> raw
    }
}

private fun integerToFloat(a: Long, kind: Int, single: Boolean, mode: Int): Long {
    val input = when (kind) {
        0 -> a.toInt().toLong()
        1 -> a.toUInt().toLong()
        else -> a
    }
    if (input == 0L) return 0L
    val negative = kind != 3 && input < 0
    val magnitude = if (negative) -input else input
    val exponent = 63 - magnitude.countLeadingZeroBits()
    val fraction = if (single) 23 else 52
    val bias = if (single) 127 else 1023
    val shift = exponent - fraction
    var normalized = if (shift <= 0) magnitude shl -shift else magnitude ushr shift
    if (shift > 0 && awayFromZero(mode, negative) && magnitude shl (64 - shift) != 0L) normalized++
    val result = ((exponent + bias - 1).toLong() shl fraction) + normalized
    val sign = if (!negative) 0L else if (single) Int.MIN_VALUE.toLong() else Long.MIN_VALUE
    return sign or result
}

private fun significand(bits: Long): Long =
    (bits and 0x000f_ffff_ffff_ffffL) or if (bits ushr 52 == 0L) 0L else (1L shl 52)

/** Compare |x*y| with |z| exactly, even when x*y would overflow or underflow. */
private fun compareProduct(x: Double, y: Double, z: Double): Int {
    if (x == 0.0 || y == 0.0) return if (z == 0.0) 0 else -1
    if (z == 0.0) return 1
    val a = x.toRawBits() and Long.MAX_VALUE
    val b = y.toRawBits() and Long.MAX_VALUE
    val c = z.toRawBits() and Long.MAX_VALUE
    val ma = significand(a)
    val mb = significand(b)
    val mc = significand(c)
    val sa = ma.countLeadingZeroBits()
    val sb = mb.countLeadingZeroBits()
    val sc = mc.countLeadingZeroBits()
    val left = ma shl sa
    val right = mb shl sb
    val high = unsignedMultiplyHigh(left, right)
    val low = left * right
    // Each significand now has its leading bit at 63. Its unbiased exponent
    // increases by 11 (63 - 52) less the shift, including for subnormals.
    val ea = maxOf(1, (a ushr 52).toInt()) - 1023 + 11 - sa
    val eb = maxOf(1, (b ushr 52).toInt()) - 1023 + 11 - sb
    val ec = maxOf(1, (c ushr 52).toInt()) - 1023 + 11 - sc
    val shift = if (high < 0) 0 else 1
    val order = (ea + eb + 1 - shift).compareTo(ec)
    if (order != 0) return order
    val top = if (shift == 0) high else (high shl 1) or (low ushr 63)
    val cmp = top.toULong().compareTo((mc shl sc).toULong())
    return if (cmp != 0 || low shl shift == 0L) cmp else 1
}

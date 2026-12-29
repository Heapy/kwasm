package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.Instr.Simd
import kotlin.math.abs

// Lane shifts wrap at a 64-bit word boundary. Select the word before extracting a lane.
internal fun laneMask(bits: Int): Long = -1L ushr (64 - bits)

internal fun lane(word: Long, bits: Int, index: Int): Long =
    (word ushr (bits * index)) and laneMask(bits)

internal fun signedLane(word: Long, bits: Int, index: Int): Long =
    (word shl (64 - (index + 1) * bits)) shr (64 - bits)

internal fun replaceLane(word: Long, bits: Int, index: Int, value: Long): Long {
    val shift = bits * index
    val mask = laneMask(bits) shl shift
    return (word and mask.inv()) or ((value shl shift) and mask)
}

/** The lane index is relative to one 64-bit half of a vector. */
internal inline fun packed(bits: Int, value: (Int) -> Long): Long {
    var result = 0L
    val mask = laneMask(bits)
    for (i in 0 until 64 / bits) result = result or ((value(i) and mask) shl (i * bits))
    return result
}

internal fun simdScalar(ins: Simd, low: Long, high: Long): Long {
    val op = ins.operation.subOpcode
    if (ins is Simd.Lane) {
        val width = 128 / ins.operation.laneCount
        val word = if (ins.lane * width < 64) low else high
        if (op == 0x121) return halfFloat(lane(word, 16, ins.lane).toInt()).toRawBits().toLong()
        return if (op == 0x15 || op == 0x18) signedLane(word, width, ins.lane) else lane(word, width, ins.lane)
    }
    if (op == 0x53) return if ((low or high) != 0L) 1L else 0L
    val bits = 8 shl ((op - 0x60) ushr 5)
    val mask = op and 0x1f == 4
    var result = 0L
    for (i in 0 until 128 / bits) {
        val value = signedLane(if (i * bits < 64) low else high, bits, i)
        if (mask) result = result or ((value ushr 63) shl i)
        else if (value == 0L) return 0L
    }
    return if (mask) result else 1L
}

/**
 * The same primitive kernel is used for either destination word. Inputs are
 * copied before writing the destination, which may alias any input register.
 * Scalar inputs always occupy the low word.
 */
internal fun simdHalf(
    ins: Simd,
    upper: Boolean,
    a0: Long,
    a1: Long,
    b0: Long,
    b1: Long,
    c0: Long,
    c1: Long,
    canonicalize: Boolean,
): Long {
    val op = deterministicOperation(ins.operation.subOpcode)
    val a = if (upper) a1 else a0
    val b = if (upper) b1 else b0
    val c = if (upper) c1 else c0
    return when (op) {
        0x0d -> {
            ins as Simd.Shuffle
            val indices = if (upper) ins.high else ins.low
            packed(8) {
                val index = lane(indices, 8, it).toInt()
                val word = when (index ushr 3) {
                    0 -> a0
                    1 -> a1
                    2 -> b0
                    else -> b1
                }
                lane(word, 8, index)
            }
        }
        0x0e -> packed(8) {
            val index = lane(b, 8, it).toInt()
            if (index >= 16) 0L else lane(if (index < 8) a0 else a1, 8, index)
        }
        0x0f -> packed(8) { a0 }
        0x10 -> packed(16) { a0 }
        0x11, 0x13 -> packed(32) { a0 }
        0x12, 0x14 -> a0
        in 0x15..0x22 -> {
            ins as Simd.Lane
            val width = 128 / ins.operation.laneCount
            if (upper == (ins.lane * width >= 64)) replaceLane(a, width, ins.lane, b0) else a
        }
        in 0x23..0x40 -> {
            val width = 8 shl ((op - 0x23) / 10)
            // Signed extension preserves equality and unsigned ordering within a lane width.
            val scalar = 0x51 + (op - 0x23) % 10
            packed(width) { -pureWideNumeric(scalar, signedLane(a, width, it), signedLane(b, width, it)) }
        }
        in 0x41..0x4c -> {
            val width = if (op < 0x47) 32 else 64
            packed(width) { -pureWideNumeric(0x5b + op - 0x41, lane(a, width, it), lane(b, width, it)) }
        }
        0x4d -> a.inv()
        0x4e -> a and b
        0x4f -> a and b.inv()
        0x50 -> a or b
        0x51 -> a xor b
        0x52 -> (a and c) or (b and c.inv())
        0x65, 0x66, 0x85, 0x86 -> {
            val bits = if (op < 0x80) 8 else 16
            val x = if (upper) b0 else a0
            val y = if (upper) b1 else a1
            packed(bits) { i ->
                val word = if (i * bits < 32) x else y
                saturate(signedLane(word, bits * 2, i), bits, op and 1 != 0)
            }
        }
        in 0x7c..0x7f -> {
            val bits = if (op < 0x7e) 8 else 16
            val signed = op and 1 == 0
            packed(bits * 2) { readLane(a, bits, 2 * it, signed) + readLane(a, bits, 2 * it + 1, signed) }
        }
        in 0x87..0x8a, in 0xa7..0xaa, in 0xc7..0xca,
        in 0x9c..0x9f, in 0xbc..0xbf, in 0xdc..0xdf -> {
            val bits = 8 shl ((op - 0x80) ushr 5)
            val multiply = op and 0x1f >= 0x1c
            val kind = (op and 0x1f) - if (multiply) 0x1c else 7
            val x = if (kind and 1 != 0) a1 else a0
            val y = if (kind and 1 != 0) b1 else b0
            val base = if (upper) 32 / bits else 0
            packed(bits * 2) {
                val left = readLane(x, bits, base + it, kind < 2)
                if (multiply) left * readLane(y, bits, base + it, kind < 2) else left
            }
        }
        0xae -> addI32x2(a, b)
        0xba -> packed(32) { i ->
            val j = 2 * i
            signedLane(a, 16, j) * signedLane(b, 16, j) + signedLane(a, 16, j + 1) * signedLane(b, 16, j + 1)
        }
        in 0xd6..0xdb -> {
            val scalar = when (op) {
                0xd6 -> 0x51
                0xd7 -> 0x52
                else -> 0x53 + 2 * (op - 0xd8)
            }
            -pureWideNumeric(scalar, a, b)
        }
        0x120 -> {
            val bits = halfBits(Float.fromBits(a0.toInt()).toDouble()).toLong()
            bits * 0x0001_0001_0001_0001L
        }
        0x122 -> {
            ins as Simd.Lane
            if (upper == (ins.lane >= 4)) {
                replaceLane(a, 16, ins.lane, halfBits(Float.fromBits(b0.toInt()).toDouble()).toLong())
            } else a
        }
        in 0x130..0x14f -> halfPrecision(op, upper, a0, a1, b, c)
        in 0x105..0x108 -> multiplyAdd(op, a, b, c, canonicalize)
        0x112 -> packed(16) { dotI8Pair(a, b, it * 2) }
        0x113 -> packed(32) {
            val i = it * 4
            lane(c, 32, it) + dotI8Pair(a, b, i) + dotI8Pair(a, b, i + 2)
        }
        0x5e, 0x5f, in 0x67..0x6a, 0x74, 0x75, 0x7a, 0x94, in 0xe0..0xff ->
            floatingHalf(op, upper, a0, a1, b, canonicalize)
        else -> integerHalf(op, a, b, b0.toInt())
    }
}

// R_idot = R_idot_add = 0. Wrap each signed pair at 16 bits before widening
// for the accumulator. Two products of -128 by -128 yield -32768.
private fun dotI8Pair(a: Long, b: Long, i: Int): Long {
    val first = signedLane(a, 8, i) * signedLane(b, 8, i)
    val second = signedLane(a, 8, i + 1) * signedLane(b, 8, i + 1)
    return (first + second).toShort().toLong()
}

internal fun addI32x2(a: Long, b: Long): Long =
    ((a + b) and 0xffffffffL) or (((a ushr 32) + (b ushr 32)) shl 32)

private fun readLane(x: Long, bits: Int, index: Int, signed: Boolean): Long =
    if (signed) signedLane(x, bits, index) else lane(x, bits, index)

private fun saturate(value: Long, bits: Int, signed: Boolean): Long {
    val bound = 1L shl (bits - 1)
    return if (signed) value.coerceIn(-bound, bound - 1) else value.coerceIn(0L, laneMask(bits))
}

private fun integerHalf(op: Int, a: Long, b: Long, shift: Int): Long {
    // The integer families repeat at 0x20 intervals, starting with i8x16.
    val width = 8 shl ((op - 0x60) ushr 5)
    val count = shift and (width - 1)
    val mask = laneMask(width)
    return packed(width) { i ->
        val x = signedLane(a, width, i)
        val y = signedLane(b, width, i)
        val u = x and mask
        val v = y and mask
        when (op and 0x1f) {
            0 -> abs(x)
            1 -> -x
            2 -> if (op == 0x62) u.countOneBits().toLong() else saturate((x * y + 0x4000) shr 15, 16, true)
            0x0b -> x shl count
            0x0c -> x shr count
            0x0d -> u ushr count
            0x0e -> x + y
            0x0f -> saturate(x + y, width, true)
            0x10 -> saturate(u + v, width, false)
            0x11 -> x - y
            0x12 -> saturate(x - y, width, true)
            0x13 -> saturate(u - v, width, false)
            0x15 -> x * y
            0x16 -> minOf(x, y)
            0x17 -> minOf(u, v)
            0x18 -> maxOf(x, y)
            0x19 -> maxOf(u, v)
            0x1b -> (u + v + 1L) ushr 1
            else -> error("invalid integer SIMD opcode $op")
        }
    }
}

private fun floatResult(value: Long, width: Int, canonicalize: Boolean): Long {
    if (width == 32) {
        if (!Float.fromBits(value.toInt()).isNaN()) return value
        return if (canonicalize) 0x7fc00000 else value or 0x400000
    }
    if (!Double.fromBits(value).isNaN()) return value
    return if (canonicalize) 0x7ff8000000000000L else value or 0x8000000000000L
}

private fun floatingHalf(op: Int, upper: Boolean, a0: Long, a1: Long, b: Long, canonicalize: Boolean): Long {
    val a = if (upper) a1 else a0
    return when (op) {
        0x5e -> if (upper) 0L else packed(32) {
            floatResult(pureWideNumeric(0xb6, if (it == 0) a0 else a1, 0), 32, canonicalize)
        }
        0x5f -> floatResult(pureWideNumeric(0xbb, if (upper) a0 ushr 32 else a0, 0), 64, canonicalize)
        0xe0 -> a and 0x7fffffff7fffffffL
        0xe1 -> a xor 0x8000000080000000uL.toLong()
        0xec -> a and Long.MAX_VALUE
        0xed -> a xor Long.MIN_VALUE
        // Pseudo-min/max are ordered selects. Equal and unordered lanes preserve the first input verbatim.
        0xea, 0xeb -> packed(32) {
            val x = lane(a, 32, it)
            val y = lane(b, 32, it)
            if (pureWideNumeric(if (op == 0xea) 0x5e else 0x5d, x, y) != 0L) y else x
        }
        0xf6, 0xf7 -> if (pureWideNumeric(if (op == 0xf6) 0x64 else 0x63, a, b) != 0L) b else a
        0xf8, 0xf9 -> packed(32) { pureWideNumeric(if (op == 0xf8) 0xfc else 0x1fc, lane(a, 32, it), 0) }
        0xfa, 0xfb -> packed(32) { pureWideNumeric(if (op == 0xfa) 0xb2 else 0xb3, lane(a, 32, it), 0) }
        0xfc, 0xfd -> if (upper) 0L else packed(32) {
            pureWideNumeric(if (op == 0xfc) 0x2fc else 0x3fc, if (it == 0) a0 else a1, 0)
        }
        0xfe, 0xff -> pureWideNumeric(if (op == 0xfe) 0xb7 else 0xb8, if (upper) a0 ushr 32 else a0, 0)
        else -> {
            val scalar = when (op) {
                in 0x67..0x6a -> op - 0x67 + 0x8d
                0x74 -> 0x9b
                0x75 -> 0x9c
                0x7a -> 0x9d
                0x94 -> 0x9e
                in 0xe3..0xe9 -> op - 0xe3 + 0x91
                in 0xef..0xf5 -> op - 0xef + 0x9f
                else -> error("invalid floating SIMD opcode $op")
            }
            if (scalar < 0x99) packed(32) {
                floatResult(pureWideNumeric(scalar, lane(a, 32, it), lane(b, 32, it)), 32, canonicalize)
            } else floatResult(pureWideNumeric(scalar, a, b), 64, canonicalize)
        }
    }
}

// Core deterministic profile, all implementation choices are zero. Keep the
// original opcode in the IR, cost callback and snapshot location.
private fun deterministicOperation(op: Int): Int = when (op) {
    0x100 -> 0x0e
    0x101, 0x102 -> op - 0x101 + 0xf8
    0x103, 0x104 -> op - 0x103 + 0xfc
    in 0x109..0x10c -> 0x52
    0x10d, 0x10e -> op - 0x10d + 0xe8
    0x10f, 0x110 -> op - 0x10f + 0xf4
    0x111 -> 0x82
    else -> op
}

private fun multiplyAdd(op: Int, a: Long, b: Long, c: Long, canonicalize: Boolean): Long {
    val negate = op and 1 == 0
    // Round at the specified lane width before adding. Fused multiply-add
    // changes continuation results across machines that differ in FMA support.
    if (op <= 0x106) return packed(32) {
        val x = lane(a, 32, it) xor if (negate) 0x80000000L else 0L
        val product = pureWideNumeric(0x94, x, lane(b, 32, it))
        floatResult(pureWideNumeric(0x92, product, lane(c, 32, it)), 32, canonicalize)
    }
    val product = pureWideNumeric(0xa2, if (negate) a xor Long.MIN_VALUE else a, b)
    return floatResult(pureWideNumeric(0xa0, product, c), 64, canonicalize)
}

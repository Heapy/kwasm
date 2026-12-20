package io.heapy.kwasm

import io.heapy.kwasm.ir.TWO_POW_32
import io.heapy.kwasm.ir.TWO_POW_32_F
import io.heapy.kwasm.ir.TWO_POW_63
import io.heapy.kwasm.ir.TWO_POW_63_F
import io.heapy.kwasm.ir.TWO_POW_64
import io.heapy.kwasm.ir.TWO_POW_64_F
import io.heapy.kwasm.ir.pureI32Binary
import io.heapy.kwasm.ir.unsignedFloatToLongBits

internal fun idiv(a: Int, b: Int): Int {
    if (b == 0) throw ExecutionTrap.divByZero()
    if (a == Int.MIN_VALUE && b == -1) throw ExecutionTrap.intOverflow()
    return a / b
}

internal fun udiv(a: Int, b: Int): Int {
    if (b == 0) throw ExecutionTrap.divByZero()
    return (a.toUInt() / b.toUInt()).toInt()
}

internal fun irem(a: Int, b: Int): Int {
    if (b == 0) throw ExecutionTrap.divByZero()
    if (a == Int.MIN_VALUE && b == -1) return 0
    return a % b
}

internal fun urem(a: Int, b: Int): Int {
    if (b == 0) throw ExecutionTrap.divByZero()
    return (a.toUInt() % b.toUInt()).toInt()
}

internal fun ldiv(a: Long, b: Long): Long {
    if (b == 0L) throw ExecutionTrap.divByZero()
    if (a == Long.MIN_VALUE && b == -1L) throw ExecutionTrap.intOverflow()
    return a / b
}

internal fun udiv64(a: Long, b: Long): Long {
    if (b == 0L) throw ExecutionTrap.divByZero()
    return (a.toULong() / b.toULong()).toLong()
}

internal fun lrem(a: Long, b: Long): Long {
    if (b == 0L) throw ExecutionTrap.divByZero()
    if (a == Long.MIN_VALUE && b == -1L) return 0L
    return a % b
}

internal fun lurem(a: Long, b: Long): Long {
    if (b == 0L) throw ExecutionTrap.divByZero()
    return (a.toULong() % b.toULong()).toLong()
}

/** Trapping operators must report a guest trap at their own source PC. */
internal fun executeI32Binary(opcode: Int, left: Int, right: Int): Int = when (opcode) {
    0x6D -> idiv(left, right)
    0x6E -> udiv(left, right)
    0x6F -> irem(left, right)
    0x70 -> urem(left, right)
    else -> pureI32Binary(opcode, left, right)
}

internal fun truncF32ToI32S(a: Float): Int {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    if (a >= -2147483648f && a < 2147483648f) return a.toInt()
    throw ExecutionTrap.intOverflow()
}

internal fun truncF32ToI32U(a: Float): Int {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    // Truncation happens before the integer-domain check, so values in
    // (-1, 0) are valid and produce zero.
    if (a > -1f && a < TWO_POW_32_F) return a.toLong().toInt()
    throw ExecutionTrap.intOverflow()
}

internal fun truncF32ToI64S(a: Float): Long {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    if (a >= -TWO_POW_63_F && a < TWO_POW_63_F) return a.toLong()
    throw ExecutionTrap.intOverflow()
}

internal fun truncF32ToI64U(a: Float): Long {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    if (a > -1f && a < TWO_POW_64_F) return unsignedFloatToLongBits(a.toDouble())
    throw ExecutionTrap.intOverflow()
}

internal fun truncF64ToI32S(a: Double): Int {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    if (a > -2147483649.0 && a < 2147483648.0) return a.toInt()
    throw ExecutionTrap.intOverflow()
}

internal fun truncF64ToI32U(a: Double): Int {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    if (a > -1.0 && a < TWO_POW_32) return a.toLong().toInt()
    throw ExecutionTrap.intOverflow()
}

internal fun truncF64ToI64S(a: Double): Long {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    if (a >= -TWO_POW_63 && a < TWO_POW_63) return a.toLong()
    throw ExecutionTrap.intOverflow()
}

internal fun truncF64ToI64U(a: Double): Long {
    if (a.isNaN()) throw ExecutionTrap.invalidConversion()
    if (a > -1.0 && a < TWO_POW_64) return unsignedFloatToLongBits(a)
    throw ExecutionTrap.intOverflow()
}

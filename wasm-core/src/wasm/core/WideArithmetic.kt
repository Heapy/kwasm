package io.heapy.kwasm

/** Wasm stack order is lhs.lo, lhs.hi, rhs.lo, rhs.hi. Pop both operands before publishing either result. */
internal fun execWideArithmetic(sub: Int, stack: RuntimeValueStack) {
    val last = stack.removeLastI64()
    val previous = stack.removeLastI64()
    if (sub == 19 || sub == 20) {
        val high = stack.removeLastI64()
        val low = stack.removeLastI64()
        if (sub == 19) {
            val sum = low + previous
            val carry = if (sum.toULong() < low.toULong()) 1L else 0L
            stack.addLastI64(sum)
            stack.addLastI64(high + last + carry)
        } else {
            val borrow = if (low.toULong() < previous.toULong()) 1L else 0L
            stack.addLastI64(low - previous)
            stack.addLastI64(high - last - borrow)
        }
    } else {
        val upper = unsignedMultiplyHigh(previous, last)
        // Each negative signed operand represents its unsigned value minus 2^64.
        val result = when (sub) {
            21 -> upper - (last and (previous shr 63)) - (previous and (last shr 63))
            22 -> upper
            else -> error("unknown wide arithmetic instruction $sub")
        }
        stack.addLastI64(previous * last)
        stack.addLastI64(result)
    }
}

/** Accumulate the middle limbs separately so each partial sum fits in 64 unsigned bits. */
private fun unsignedMultiplyHigh(a: Long, b: Long): Long {
    val mask = 0xffff_ffffL
    val al = a and mask
    val ah = a ushr 32
    val bl = b and mask
    val bh = b ushr 32
    val first = ah * bl + ((al * bl) ushr 32)
    val second = al * bh + (first and mask)
    return ah * bh + (first ushr 32) + (second ushr 32)
}

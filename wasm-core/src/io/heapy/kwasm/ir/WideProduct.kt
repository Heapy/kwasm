package io.heapy.kwasm.ir

/** Accumulate the middle limbs separately so each partial sum fits in 64 unsigned bits. */
internal fun unsignedMultiplyHigh(a: Long, b: Long): Long {
    val mask = 0xffff_ffffL
    val al = a and mask
    val ah = a ushr 32
    val bl = b and mask
    val bh = b ushr 32
    val first = ah * bl + ((al * bl) ushr 32)
    val second = al * bh + (first and mask)
    return ah * bh + (first ushr 32) + (second ushr 32)
}

package io.heapy.kwasm

/** Byte offsets may be unaligned. Callers check the complete range before making any change. */
internal expect fun ByteArray.readHalfWord(p: Int): Int
internal expect fun ByteArray.writeHalfWord(p: Int, bits: Int)
internal expect fun ByteArray.readWord(p: Int): Int
internal expect fun ByteArray.writeWord(p: Int, bits: Int)
internal expect fun ByteArray.readDoubleWord(p: Int): Long
internal expect fun ByteArray.writeDoubleWord(p: Int, bits: Long)

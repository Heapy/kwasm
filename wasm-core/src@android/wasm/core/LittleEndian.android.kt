package io.heapy.kwasm

/** Callers check the complete range once, before reading or writing any byte. */
internal actual fun ByteArray.readHalfWord(p: Int): Int =
    (this[p].toInt() and 255) or ((this[p + 1].toInt() and 255) shl 8)

internal actual fun ByteArray.writeHalfWord(p: Int, bits: Int) {
    this[p] = bits.toByte()
    this[p + 1] = (bits ushr 8).toByte()
}

internal actual fun ByteArray.readWord(p: Int): Int =
    (this[p].toInt() and 255) or ((this[p + 1].toInt() and 255) shl 8) or
        ((this[p + 2].toInt() and 255) shl 16) or (this[p + 3].toInt() shl 24)

internal actual fun ByteArray.readDoubleWord(p: Int): Long =
    (readWord(p).toLong() and 0xffff_ffffL) or (readWord(p + 4).toLong() shl 32)

internal actual fun ByteArray.writeWord(p: Int, bits: Int) {
    this[p] = bits.toByte()
    this[p + 1] = (bits ushr 8).toByte()
    this[p + 2] = (bits ushr 16).toByte()
    this[p + 3] = (bits ushr 24).toByte()
}

internal actual fun ByteArray.writeDoubleWord(p: Int, bits: Long) {
    writeWord(p, bits.toInt())
    writeWord(p + 4, (bits ushr 32).toInt())
}

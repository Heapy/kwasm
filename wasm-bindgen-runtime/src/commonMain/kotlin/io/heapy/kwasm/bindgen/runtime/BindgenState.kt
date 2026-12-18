package io.heapy.kwasm.bindgen.runtime

import io.heapy.kwasm.SnapshotFormatException

internal class BindgenStateWriter(size: Int) {
    private val output: ByteArray = ByteArray(size)
    private var offset: Int = 0

    fun u8(value: Int) {
        output[offset++] = value.toByte()
    }

    fun u16(value: Int) {
        u8(value)
        u8(value ushr 8)
    }

    fun u32(value: Int) {
        u8(value)
        u8(value ushr 8)
        u8(value ushr 16)
        u8(value ushr 24)
    }

    fun bytes(value: ByteArray) {
        value.copyInto(output, destinationOffset = offset)
        offset += value.size
    }

    fun result(): ByteArray {
        check(offset == output.size)
        return output
    }
}

internal class BindgenStateReader(
    private val input: ByteArray,
) {
    private var offset: Int = 0
    val remaining: Int get() = input.size - offset

    fun requireMagic(expected: ByteArray) {
        val actual = bytes(expected.size, "snapshot magic")
        if (!actual.contentEquals(expected)) {
            throw SnapshotFormatException("invalid kwasm bindgen state magic")
        }
    }

    fun u8(label: String): Int {
        requireAvailable(1, label)
        return input[offset++].toInt() and 0xFF
    }

    fun u16(label: String): Int =
        u8(label) or (u8(label) shl 8)

    fun positiveInt(label: String): Int {
        val value = u32(label)
        if (value == 0u || value > Int.MAX_VALUE.toUInt()) {
            throw SnapshotFormatException("$label must be in 1..${Int.MAX_VALUE}")
        }
        return value.toInt()
    }

    fun nonNegativeInt(label: String): Int {
        val value = u32(label)
        if (value > Int.MAX_VALUE.toUInt()) {
            throw SnapshotFormatException("$label exceeds ${Int.MAX_VALUE}")
        }
        return value.toInt()
    }

    fun bytes(size: Int, label: String): ByteArray {
        requireAvailable(size, label)
        val result = input.copyOfRange(offset, offset + size)
        offset += size
        return result
    }

    fun requireEnd() {
        if (offset != input.size) {
            throw SnapshotFormatException(
                "kwasm bindgen state payload has ${input.size - offset} trailing bytes",
            )
        }
    }

    private fun u32(label: String): UInt =
        u8(label).toUInt() or
            (u8(label).toUInt() shl 8) or
            (u8(label).toUInt() shl 16) or
            (u8(label).toUInt() shl 24)

    private fun requireAvailable(size: Int, label: String) {
        if (size < 0 || size > input.size - offset) {
            throw SnapshotFormatException(
                "truncated kwasm bindgen state $label",
            )
        }
    }
}

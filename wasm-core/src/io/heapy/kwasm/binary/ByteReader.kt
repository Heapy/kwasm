package io.heapy.kwasm.binary

/**
 * Unsigned + signed LEB128 and primitive reader over a byte array.
 *
 * The WebAssembly binary format is little-endian and uses LEB128 for all
 * variable-length integers. This reader tracks a position and bounds-checks
 * every read, throwing [WasmDecodeException] on malformed input.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class ByteReader private constructor(
    private val storage: ByteArray,
    private val start: Int,
    public val size: Int,
    public val baseOffset: Int,
) {
    /** Own the caller's bytes once. Bounded children only share this private copy. */
    public constructor(data: ByteArray, baseOffset: Int = 0) : this(data.copyOf(), 0, data.size, baseOffset)

    public var pos: Int = 0
        private set

    public val remaining: Int get() = size - pos
    public val absolutePosition: Int get() = baseOffset + pos
    public fun isEof(): Boolean = pos >= size

    public fun readByte(): Byte {
        if (pos >= size) fail("unexpected end of input")
        return storage[start + pos++]
    }

    public fun peekByte(): Byte {
        if (pos >= size) fail("unexpected end of input")
        return storage[start + pos]
    }

    /** Check the full range before advancing, even for an unaligned fixed-width read. */
    private fun take(n: Int): Int {
        if (n < 0 || n > remaining) {
            fail("unexpected end of input reading $n bytes (remaining=$remaining)")
        }
        val index = start + pos
        pos += n
        return index
    }

    public fun readBytes(n: Int): ByteArray {
        val index = take(n)
        return storage.copyOfRange(index, index + n)
    }

    /** Read a bounded child reader while retaining absolute error positions. */
    public fun readReader(n: Int): ByteReader {
        val childOffset = absolutePosition
        return ByteReader(storage, take(n), n, childOffset)
    }

    /** A nested module must not retain an enclosing buffer through a custom section. */
    internal val ownsRemainingBytes: Boolean get() = remaining == storage.size

    internal fun readRemainingSlice(share: Boolean): Slice {
        val length = remaining
        return if (share) Slice(storage, take(length), length) else Slice(readBytes(length), 0, length)
    }

    /** An immutable range of owned bytes. Each read gets an independent cursor. */
    internal class Slice(private val data: ByteArray, private val first: Int, private val length: Int) {
        fun reader(): ByteReader = ByteReader(data, first, length, 0)
        fun bytes(): ByteArray = data.copyOfRange(first, first + length)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Slice || length != other.length) return false
            for (i in 0 until length) if (data[first + i] != other.data[other.first + i]) return false
            return true
        }

        override fun hashCode(): Int {
            var hash = 1
            for (i in first until first + length) hash = 31 * hash + data[i]
            return hash
        }
    }

    /** Supply only the consumed module to the builder, even inside a larger envelope. */
    internal fun buildModule(builder: ModuleBuilder, moduleStart: Int): Module {
        val first = start + moduleStart
        val last = start + pos
        val bytes = if (first == 0 && last == storage.size) storage else storage.copyOfRange(first, last)
        return builder.buildOwned(bytes)
    }

    /** Read an unsigned vector/section size after proving that it fits [Int]. */
    public fun readSize(label: String, maximum: Int = Int.MAX_VALUE): Int {
        val offset = absolutePosition
        val value = readU32()
        if (value > Int.MAX_VALUE.toUInt()) {
            throw WasmDecodeException("$label is too large: $value", offset)
        }
        val size = value.toInt()
        if (size > maximum) {
            throw WasmDecodeException("$label $size exceeds available/allowed size $maximum", offset)
        }
        return size
    }

    internal fun fail(message: String): Nothing =
        throw WasmDecodeException(message, absolutePosition)

    public fun readU32Le(): UInt {
        val index = take(4)
        val v = (storage[index].toInt() and 0xFF) or
            ((storage[index + 1].toInt() and 0xFF) shl 8) or
            ((storage[index + 2].toInt() and 0xFF) shl 16) or
            ((storage[index + 3].toInt() and 0xFF) shl 24)
        return v.toUInt()
    }

    public fun readF32(): Float = Float.fromBits(readU32Le().toInt())

    public fun readF64(): Double = Double.fromBits(readI64Le())

    internal fun readI64Le(): Long {
        val index = take(8)
        var bits = 0L
        for (i in 0 until 8) bits = bits or ((storage[index + i].toLong() and 0xFFL) shl (8 * i))
        return bits
    }

    /** Unsigned LEB128 up to 32 bits. */
    public fun readU32(): UInt {
        val start = absolutePosition
        var result = 0u
        for (index in 0 until 5) {
            val b = readByte().toInt() and 0xFF
            val payload = b and 0x7F
            if (index == 4 && payload > 0x0F) {
                throw WasmDecodeException("u32 LEB128 has non-zero unused bits", start)
            }
            result = result or (payload.toUInt() shl (index * 7))
            if ((b and 0x80) == 0) {
                return result
            }
        }
        throw WasmDecodeException("u32 LEB128 is longer than 5 bytes", start)
    }

    /** Unsigned LEB128 up to 64 bits. */
    public fun readU64(): ULong {
        val start = absolutePosition
        var result = 0UL
        for (index in 0 until 10) {
            val b = readByte().toInt() and 0xFF
            val payload = b and 0x7F
            if (index == 9 && payload > 0x01) {
                throw WasmDecodeException("u64 LEB128 has non-zero unused bits", start)
            }
            result = result or (payload.toULong() shl (index * 7))
            if ((b and 0x80) == 0) {
                return result
            }
        }
        throw WasmDecodeException("u64 LEB128 is longer than 10 bytes", start)
    }

    /** Signed LEB128 up to 32 bits. */
    public fun readS32(): Int {
        return readSignedLeb(32, 5).toInt()
    }

    /** Signed LEB128 up to 33 bits, used by heap and block types. */
    public fun readS33(): Long = readSignedLeb(33, 5)

    /** Signed LEB128 up to 64 bits. */
    public fun readS64(): Long = readSignedLeb(64, 10)

    private fun readSignedLeb(bits: Int, maxBytes: Int): Long {
        val start = absolutePosition
        var result = 0UL
        var shift = 0
        for (index in 0 until maxBytes) {
            val b = readByte().toInt() and 0xFF
            val payload = b and 0x7F
            val remainingBits = bits - shift
            if (remainingBits < 7) {
                val usedMask = (1 shl remainingBits) - 1
                val unused = payload and usedMask.inv() and 0x7F
                val sign = payload and (1 shl (remainingBits - 1))
                val expectedUnused = if (sign == 0) 0 else 0x7F and usedMask.inv()
                if (unused != expectedUnused) {
                    throw WasmDecodeException("s$bits LEB128 has invalid unused sign bits", start)
                }
            }
            if (shift < 64) {
                result = result or (payload.toULong() shl shift)
            }
            shift += 7
            if ((b and 0x80) == 0) {
                if ((b and 0x40) != 0 && shift < bits) {
                    result = result or (ULong.MAX_VALUE shl shift)
                }
                return result.toLong()
            }
        }
        throw WasmDecodeException("s$bits LEB128 is longer than $maxBytes bytes", start)
    }

    /** Read a length-prefixed UTF-8 name. */
    public fun readName(maximum: Int = remaining): String {
        val len = readSize("UTF-8 name length", minOf(remaining, maximum))
        val index = take(len)
        return decodeUtf8Strict(storage, index, index + len, baseOffset - start)
    }

    public fun readU32AsInt(): Int = readU32().toInt()
    public fun readU64AsLong(): Long = readU64().toLong()
}

/**
 * Strict UTF-8 decoder used by binary names. Invalid, overlong, surrogate, and
 * out-of-range scalar encodings are rejected with their absolute byte offset.
 */
private fun decodeUtf8Strict(bytes: ByteArray, start: Int, end: Int, offset: Int): String {
    val result = StringBuilder(end - start)
    var i = start
    while (i < end) {
        val first = i
        val b0 = bytes[i++].toInt() and 0xFF
        val codePoint = when {
            b0 <= 0x7F -> b0
            b0 in 0xC2..0xDF -> {
                val b1 = continuation(bytes, i++, end, offset)
                ((b0 and 0x1F) shl 6) or (b1 and 0x3F)
            }
            b0 in 0xE0..0xEF -> {
                val b1 = continuation(bytes, i++, end, offset)
                val b2 = continuation(bytes, i++, end, offset)
                if (b0 == 0xE0 && b1 < 0xA0 || b0 == 0xED && b1 >= 0xA0) {
                    throw WasmDecodeException("invalid UTF-8 scalar value", offset + first)
                }
                ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
            }
            b0 in 0xF0..0xF4 -> {
                val b1 = continuation(bytes, i++, end, offset)
                val b2 = continuation(bytes, i++, end, offset)
                val b3 = continuation(bytes, i++, end, offset)
                if (b0 == 0xF0 && b1 < 0x90 || b0 == 0xF4 && b1 >= 0x90) {
                    throw WasmDecodeException("invalid UTF-8 scalar value", offset + first)
                }
                ((b0 and 0x07) shl 18) or
                    ((b1 and 0x3F) shl 12) or
                    ((b2 and 0x3F) shl 6) or
                    (b3 and 0x3F)
            }
            else -> throw WasmDecodeException("invalid UTF-8 leading byte 0x${b0.toString(16)}", offset + first)
        }
        if (codePoint <= 0xFFFF) {
            result.append(codePoint.toChar())
        } else {
            val value = codePoint - 0x10000
            result.append((0xD800 + (value shr 10)).toChar())
            result.append((0xDC00 + (value and 0x3FF)).toChar())
        }
    }
    return result.toString()
}

private fun continuation(bytes: ByteArray, index: Int, end: Int, offset: Int): Int {
    if (index >= end) {
        throw WasmDecodeException("truncated UTF-8 sequence", offset + index)
    }
    val value = bytes[index].toInt() and 0xFF
    if (value !in 0x80..0xBF) {
        throw WasmDecodeException("invalid UTF-8 continuation byte 0x${value.toString(16)}", offset + index)
    }
    return value
}

package io.heapy.kwasm.wat

/**
 * Builds the WebAssembly binary format: little-endian primitives, LEB128
 * variable-length integers, length-prefixed vectors, and section framing.
 *
 * Used by [WatComposer] to translate parsed WAT into bytes.
 */
public class BinaryWriter {
    private var buffer = ByteArray(64)
    private var length = 0

    public fun toByteArray(): ByteArray = buffer.copyOf(length)

    private fun reserve(count: Int) {
        if (count > Int.MAX_VALUE - length) throw WatException("binary exceeds supported size")
        val required = length + count
        if (required > buffer.size) buffer = buffer.copyOf(maxOf(required, buffer.size * 2))
    }

    private fun addByte(b: Int) {
        reserve(1)
        buffer[length++] = b.toByte()
    }

    public fun writeByte(b: Int): BinaryWriter = apply { addByte(b) }

    public fun writeBytes(b: ByteArray): BinaryWriter = apply {
        reserve(b.size)
        b.copyInto(buffer, length)
        length += b.size
    }

    public fun writeU32Le(v: Int): BinaryWriter {
        addByte(v); addByte(v shr 8); addByte(v shr 16); addByte(v shr 24)
        return this
    }

    public fun writeF32(v: Float): BinaryWriter = writeU32Le(v.toRawBits())
    public fun writeF64(v: Double): BinaryWriter {
        val bits = v.toRawBits()
        for (i in 0 until 8) addByte((bits shr (8 * i)).toInt())
        return this
    }

    /** Unsigned LEB128 (32-bit). */
    public fun writeU32(v: UInt): BinaryWriter = writeU32(v.toLong() and 0xFFFFFFFFL)
    public fun writeU32(v: Long): BinaryWriter = writeU64(v.toULong())

    internal fun writeU64(v: ULong): BinaryWriter {
        var value = v.toLong()
        while (true) {
            var b = (value and 0x7F).toInt()
            value = value ushr 7
            if (value != 0L) b = b or 0x80
            addByte(b)
            if (value == 0L) break
        }
        return this
    }

    /** Unsigned LEB128 of an [Int] value treated as unsigned. */
    public fun writeU32Int(v: Int): BinaryWriter = writeU32(v.toLong() and 0xFFFFFFFFL)

    /** Signed LEB128 (32/64-bit). */
    public fun writeS32(v: Int): BinaryWriter = writeS64(v.toLong())
    public fun writeS64(v: Long): BinaryWriter {
        var value = v
        var more = true
        while (more) {
            var b = (value and 0x7F).toInt()
            value = value shr 7 // arithmetic shift (sign-extends)
            val signBit = b and 0x40
            if ((value == 0L && signBit == 0) || (value == -1L && signBit != 0)) {
                more = false
            } else {
                b = b or 0x80
            }
            addByte(b)
        }
        return this
    }

    public fun writeName(s: String): BinaryWriter {
        val bytes = encodeUtf8(s)
        writeU32(bytes.size.toLong())
        writeBytes(bytes)
        return this
    }

    /** Write a section: id, size, body. */
    public fun writeSection(id: Int, body: BinaryWriter.() -> Unit): BinaryWriter {
        val tmp = BinaryWriter()
        tmp.body()
        addByte(id)
        writeU32(tmp.size().toLong())
        reserve(tmp.length)
        tmp.buffer.copyInto(buffer, length, endIndex = tmp.length)
        length += tmp.length
        return this
    }

    public fun writeRawSection(id: Int, bytes: ByteArray): BinaryWriter {
        addByte(id)
        writeU32(bytes.size.toLong())
        writeBytes(bytes)
        return this
    }

    public fun size(): Int = length

    public fun writeVector(elements: List<BinaryWriter.() -> Unit>): BinaryWriter {
        writeU32(elements.size.toLong())
        for (e in elements) e(this)
        return this
    }

    public companion object {
        public fun encodeUtf8(s: String): ByteArray = s.encodeToByteArray()
    }
}

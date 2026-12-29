package io.heapy.kwasm.component

import io.heapy.kwasm.ExternalValue
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ValType

internal fun Value.i32(): Int = (this as? Value.I32)?.v ?: trap("expected canonical i32")
internal fun Int.address(): Long = toUInt().toLong()

internal fun Value.bits(): Long = when (this) {
    is Value.I32 -> v.address()
    is Value.I64 -> v
    is Value.F32 -> v.toRawBits().address()
    is Value.F64 -> v.toRawBits()
    else -> trap("invalid canonical scalar")
}

internal fun ValType.value(bits: Long): Value = when (this) {
    ValType.I32 -> Value.I32(bits.toInt())
    ValType.I64 -> Value.I64(bits)
    ValType.F32 -> Value.F32(Float.fromBits(bits.toInt()))
    ValType.F64 -> Value.F64(Double.fromBits(bits))
    else -> trap("invalid canonical slot")
}

internal fun Long.canonicalCount(): Int {
    if (this !in 0..Int.MAX_VALUE.toLong()) trap("canonical length exceeds limits")
    return toInt()
}

/** Resolve the backing storage again after realloc, which may grow memory. */
internal class CanonicalMemory(val frame: Activation, val options: Options) {
    private val limits = frame.runtime.limits
    private var bytesLeft = limits.maxTransferBytes
    private var itemsLeft = limits.maxElements

    val memory: MemoryInstance
        get() = (frame.core(options.memory ?: trap("canonical operation requires memory")) as ExternalValue.Memory).memory

    fun charge(count: Int, stride: Int, items: Boolean = true): Int {
        val bytes = count.toLong() * stride
        if (count < 0 || bytes > bytesLeft || (items && count > itemsLeft)) trap("canonical transfer exceeds limits")
        bytesLeft -= bytes.toInt()
        if (items) itemsLeft -= count
        return bytes.toInt()
    }

    fun check(address: Long, alignment: Int, bytes: Int) {
        if (address % alignment != 0L) trap("misaligned canonical address $address (alignment $alignment)")
        memory.checkRange(address, bytes)
    }

    suspend fun allocate(alignment: Int, bytes: Int): Long {
        val realloc = options.realloc ?: trap("canonical operation requires realloc")
        val type = options.pointer.type
        val zero = type.value(0)
        val params = listOf(zero, zero, type.value(alignment.toLong()), type.value(bytes.toLong()))
        val ptr = frame.invoke(realloc, params).single().bits()
        check(ptr, alignment, bytes)
        return ptr
    }

    fun read(address: Long, width: Int): Long = when (width) {
        1 -> memory.loadByte(address).toLong() and 255
        2 -> memory.loadU16(address).toLong()
        4 -> memory.loadI32(address).address()
        8 -> memory.loadI64(address)
        else -> error("invalid scalar size")
    }

    fun write(address: Long, width: Int, value: Long) {
        when (width) {
            1 -> memory.storeByte(address, value.toInt())
            2 -> memory.storeI16(address, value.toInt())
            4 -> memory.storeI32(address, value.toInt())
            8 -> memory.storeI64(address, value)
            else -> error("invalid scalar size")
        }
    }

    private val stringAlignment get() = if (options.encoding == Encoding.UTF8) 1 else 2

    fun string(ptr: Long, length: Long): String {
        val compact = options.encoding == Encoding.COMPACT
        val tag = if (compact) options.pointer.utf16Tag else 0L
        val wide = options.encoding == Encoding.UTF16 || length and tag != 0L
        val units = (length and tag.inv()).canonicalCount()
        val bytes = charge(units, if (wide) 2 else 1, items = false)
        check(ptr, stringAlignment, bytes)
        if (wide) {
            val text = CharArray(units) { memory.loadU16(ptr + 2L * it).toChar() }
            return text.concatToString().also { it.requireScalars() }
        }
        val text = memory.load(ptr, bytes)
        if (compact) return CharArray(bytes) { (text[it].toInt() and 255).toChar() }.concatToString()
        return try {
            text.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            trap("invalid UTF-8 string")
        }
    }

    suspend fun putString(value: String): Pair<Long, Long> {
        value.requireScalars()
        val compact = options.encoding == Encoding.COMPACT
        val wide = options.encoding == Encoding.UTF16 || compact && value.any { it.code > 255 }
        val size: Int
        val data: ByteArray?
        when {
            wide -> {
                data = null
                size = charge(value.length, 2, items = false)
            }
            compact -> {
                size = charge(value.length, 1, items = false)
                data = ByteArray(size) { value[it].code.toByte() }
            }
            else -> {
                if (value.length > bytesLeft) trap("string exceeds transfer limit")
                data = value.encodeToByteArray()
                size = charge(data.size, 1, items = false)
            }
        }
        val ptr = allocate(stringAlignment, size)
        if (data != null) memory.store(ptr, data)
        else for (i in value.indices) memory.storeI16(ptr + 2L * i, value[i].code)
        val length = if (wide) value.length.toLong() else size.toLong()
        return ptr to if (wide && compact) length or options.pointer.utf16Tag else length
    }
}

internal fun String.requireScalars() {
    var i = 0
    while (i < length) {
        val char = this[i++]
        if (char.isHighSurrogate()) {
            if (i == length || !this[i++].isLowSurrogate()) trap("invalid UTF-16 surrogate pair")
        } else if (char.isLowSurrogate()) trap("unpaired UTF-16 surrogate")
    }
}

internal fun scalar(value: Int): Int {
    if (value !in 0..0x10ffff || value in 0xd800..0xdfff) trap("invalid Unicode scalar")
    return value
}

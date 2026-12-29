package io.heapy.kwasm.wasi

import io.heapy.kwasm.ExecutionTrap
import io.heapy.kwasm.MemoryInstance

internal class GuestMemory(
    private val memory: MemoryInstance,
) {
    // A host callback can run another guest. Only this process's memory accesses translate to FAULT.
    private inline fun <T> access(block: MemoryInstance.() -> T): T =
        try {
            memory.block()
        } catch (_: ExecutionTrap) {
            fail(WasiErrno.FAULT)
        }

    fun check(address: Long, length: Int) {
        if (length < 0) fail(WasiErrno.OVERFLOW)
        access { checkRange(address, length) }
    }

    fun read(address: Long, length: Int): ByteArray = access { load(address, length) }

    fun gather(vector: GuestIovec, target: ByteArray, offset: Int) =
        access { loadInto(vector.address, target, offset, vector.length) }

    fun scatter(vector: GuestIovec, source: ByteArray, offset: Int, length: Int) =
        access { store(vector.address, source, offset, length) }

    fun readUtf8(address: Long, length: Int): String {
        return access {
            try {
                readRegion(address, length) { bytes, start, count ->
                    bytes.decodeToString(start, start + count, throwOnInvalidSequence = true)
                }
            } catch (_: CharacterCodingException) {
                fail(WasiErrno.ILSEQ)
            }
        }
    }

    fun write(address: Long, bytes: ByteArray) = access { store(address, bytes) }

    fun writePrefix(address: Long, bytes: ByteArray, maximum: Int): Int {
        val count = minOf(bytes.size, maximum)
        access { store(address, bytes, length = count) }
        return count
    }

    fun zero(address: Long, length: Int) = access { fill(address, length.toLong(), 0) }
    fun writeU8(address: Long, value: Int) = access { storeByte(address, value) }
    fun writeU16(address: Long, value: Int) = access { storeI16(address, value) }
    fun writeU32(address: Long, value: UInt) = access { storeI32(address, value.toInt()) }
    fun writeU64(address: Long, value: ULong) = access { storeI64(address, value.toLong()) }

    fun readU8(address: Long): Int = access { loadByte(address) }
    fun readU16(address: Long): Int = access { loadU16(address) }
    fun readU32(address: Long): UInt = access { loadI32(address).toUInt() }
    fun readU64(address: Long): ULong = access { loadI64(address).toULong() }
}

internal fun ByteArray.writeU32(
    offset: Int,
    value: UInt,
) {
    repeat(4) { index ->
        this[offset + index] = (value shr (index * 8)).toByte()
    }
}

internal fun ByteArray.writeU64(
    offset: Int,
    value: ULong,
) {
    repeat(8) { index ->
        this[offset + index] = (value shr (index * 8)).toByte()
    }
}

internal fun checkedProduct(left: Int, right: Int): Int {
    if (left < 0 || right < 0 || left > Int.MAX_VALUE / right) fail(WasiErrno.OVERFLOW)
    return left * right
}

internal fun fail(errno: WasiErrno): Nothing = throw WasiFileSystemException(errno)

package io.heapy.kwasm.wasi

import io.heapy.kwasm.MemoryInstance

internal data class GuestIovec(
    val address: Long,
    val length: Int,
)

internal class GuestMemory(
    private val memory: MemoryInstance,
) {
    fun check(address: Long, length: Int) {
        if (length < 0) fail(WasiErrno.OVERFLOW)
        memory.checkRange(address, length)
    }

    fun read(address: Long, length: Int): ByteArray {
        check(address, length)
        return memory.load(address, length)
    }

    fun readUtf8(address: Long, length: Int): String {
        check(address, length)
        return try {
            memory.readRegion(address, length) { bytes, start, count ->
                bytes.decodeToString(start, start + count, throwOnInvalidSequence = true)
            }
        } catch (_: CharacterCodingException) {
            fail(WasiErrno.ILSEQ)
        }
    }

    fun write(address: Long, bytes: ByteArray) {
        check(address, bytes.size)
        memory.store(address, bytes)
    }

    fun writePrefix(address: Long, bytes: ByteArray, maximum: Int): Int {
        val count = minOf(bytes.size, maximum)
        check(address, count)
        memory.store(address, bytes, length = count)
        return count
    }

    fun zero(address: Long, length: Int) {
        check(address, length)
        memory.fill(address, length, 0)
    }

    fun writeU8(address: Long, value: Int) {
        memory.storeByte(address, value)
    }

    fun writeU16(address: Long, value: Int) = memory.storeI16(address, value)
    fun writeU32(address: Long, value: UInt) = memory.storeI32(address, value.toInt())
    fun writeU64(address: Long, value: ULong) = memory.storeI64(address, value.toLong())

    fun readU8(address: Long): Int = memory.loadByte(address)
    fun readU16(address: Long): Int = memory.loadU16(address)
    fun readU32(address: Long): UInt = memory.loadI32(address).toUInt()
    fun readU64(address: Long): ULong = memory.loadI64(address).toULong()

    inline fun transfer(
        iovecs: List<GuestIovec>,
        resultAddress: Long,
        operation: (GuestIovec, Long) -> Int,
    ): WasiErrno {
        check(resultAddress, 4)
        var total = 0L
        for (iovec in iovecs) {
            if (iovec.length == 0) continue
            val count = try {
                operation(iovec, total).also {
                    if (it !in 0..iovec.length) fail(WasiErrno.IO)
                }
            } catch (failure: WasiFileSystemException) {
                // Earlier vectors have already advanced a stream or modified a file.
                // Report that prefix so the guest can resume at the first untransferred byte.
                if (total == 0L) throw failure
                break
            }
            total += count
            if (count < iovec.length) break
        }
        // readIovecs checked the aggregate capacity before the first host call.
        writeU32(resultAddress, total.toUInt())
        return WasiErrno.SUCCESS
    }

    fun readIovecs(
        address: Long,
        count: Int,
        maximumCount: Int,
    ): List<GuestIovec> {
        if (count > maximumCount) fail(WasiErrno.INVAL)
        val tableBytes = checkedProduct(count, 8)
        check(address, tableBytes)
        var capacity = 0L
        return List(count) { index ->
            val entryAddress = address + index * 8L
            val bufferAddress = readU32(entryAddress).toLong()
            val length = readU32(entryAddress + 4)
            if (length > Int.MAX_VALUE.toUInt()) fail(WasiErrno.OVERFLOW)
            capacity += length.toLong()
            if (capacity > UInt.MAX_VALUE.toLong()) fail(WasiErrno.OVERFLOW)
            GuestIovec(bufferAddress, length.toInt()).also {
                check(it.address, it.length)
            }
        }
    }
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

// Preview 1 makes FD_TELL implicit in FD_SEEK. Keep the explicit masks for
// fdstat and snapshots, and compare the effective rights at each operation.
internal fun checkedProduct(left: Int, right: Int): Int {
    if (left < 0 || right < 0 || left > Int.MAX_VALUE / right) fail(WasiErrno.OVERFLOW)
    return left * right
}

internal fun fail(errno: WasiErrno): Nothing = throw WasiFileSystemException(errno)

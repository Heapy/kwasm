package io.heapy.kwasm.wasi

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType.I32
import io.heapy.kwasm.binary.ValType.I64
import kotlinx.coroutines.yield

/** Owns descriptors and process data. The caller supplies memory for each operation. */
internal class WasiProcess(val config: WasiConfig) {
    val descriptors = WasiDescriptorTable(config)
    val vectorIo = WasiVectorIo(descriptors, config.limits)
    private val encodedArguments: List<ByteArray> =
        config.arguments.map { (it.encodeToByteArray() + 0) }
    private val encodedEnvironment: List<ByteArray> =
        config.environment.map { (name, value) -> ("$name=$value".encodeToByteArray() + 0) }

    private fun writeStringSizes(
        memory: GuestMemory,
        countAddress: Long,
        sizeAddress: Long,
        strings: List<ByteArray>,
    ): WasiErrno {
        val byteCount = strings.fold(0uL) { total, bytes -> total + bytes.size.toULong() }
        if (strings.size.toULong() > UInt.MAX_VALUE.toULong() ||
            byteCount > UInt.MAX_VALUE.toULong()
        ) {
            fail(WasiErrno.OVERFLOW)
        }
        memory.check(countAddress, 4)
        memory.check(sizeAddress, 4)
        memory.writeU32(countAddress, strings.size.toUInt())
        memory.writeU32(sizeAddress, byteCount.toUInt())
        return WasiErrno.SUCCESS
    }

    private fun writeStringVector(
        memory: GuestMemory,
        pointerTableAddress: Long,
        bufferAddress: Long,
        strings: List<ByteArray>,
    ): WasiErrno {
        val tableSize = checkedProduct(strings.size, 4)
        val dataSize = strings.fold(0L) { total, bytes ->
            checkedAdd(total, bytes.size.toLong())
        }
        if (dataSize > UInt.MAX_VALUE.toLong()) fail(WasiErrno.OVERFLOW)
        memory.check(pointerTableAddress, tableSize)
        memory.check(bufferAddress, dataSize.toInt())

        var current = bufferAddress
        strings.forEachIndexed { index, bytes ->
            if (current > UInt.MAX_VALUE.toLong()) fail(WasiErrno.OVERFLOW)
            memory.writeU32(pointerTableAddress + index * 4L, current.toUInt())
            memory.write(current, bytes)
            current += bytes.size
        }
        return WasiErrno.SUCCESS
    }

    private suspend fun randomGet(
        memory: GuestMemory,
        address: Long,
        length: Int,
    ): WasiErrno {
        memory.check(address, length)
        if (length > config.limits.maxTransferBytes) fail(WasiErrno.TOOBIG)
        val bytes = ByteArray(length)
        try {
            config.random.fill(bytes)
        } catch (_: WasiRandomException) {
            fail(WasiErrno.IO)
        }
        memory.write(address, bytes)
        return WasiErrno.SUCCESS
    }

    companion object {
        val operations: Map<String, WasiOperation> = buildMap {
            errno("args_get", I32, I32) { memory, args ->
                writeStringVector(memory, ptr(args, 0), ptr(args, 1), encodedArguments)
            }
            errno("args_sizes_get", I32, I32) { memory, args ->
                writeStringSizes(memory, ptr(args, 0), ptr(args, 1), encodedArguments)
            }
            errno("environ_get", I32, I32) { memory, args ->
                writeStringVector(memory, ptr(args, 0), ptr(args, 1), encodedEnvironment)
            }
            errno("environ_sizes_get", I32, I32) { memory, args ->
                writeStringSizes(memory, ptr(args, 0), ptr(args, 1), encodedEnvironment)
            }
            errno("clock_res_get", I32, I32) { memory, args ->
                val resolution = config.clock.resolutionNanos(i32(args, 0))
                    ?: fail(WasiErrno.INVAL)
                memory.writeU64(ptr(args, 1), resolution)
                WasiErrno.SUCCESS
            }
            errno("clock_time_get", I32, I64, I32) { memory, args ->
                val time = config.clock.timeNanos(i32(args, 0), i64(args, 1).toULong())
                    ?: fail(WasiErrno.INVAL)
                memory.writeU64(ptr(args, 2), time)
                WasiErrno.SUCCESS
            }
            registerFiles()
            registerVectorIo()
            registerPaths()
            registerPoll()
            put("proc_exit", WasiOperation(FuncType(listOf(I32), emptyList())) { _, args ->
                throw WasiProcessExit(i32(args, 0).toUInt())
            })
            errno("random_get", I32, I32) { memory, args ->
                randomGet(memory, ptr(args, 0), size(args, 1))
            }
            errno("sched_yield") { _, _ ->
                yield()
                WasiErrno.SUCCESS
            }
            errno("proc_raise", I32) { _, args ->
                // WASI signal numbers and default actions are independent of host POSIX constants.
                when (val signal = i32(args, 0)) {
                    13, 16, 17, 22, 27 -> WasiErrno.SUCCESS
                    in 18..21 -> WasiErrno.NOTSUP // no process group to resume a stopped guest
                    in 1..30 -> throw WasiProcessExit(128u + signal.toUInt())
                    else -> WasiErrno.INVAL
                }
            }
            registerSockets()
        }
    }
}

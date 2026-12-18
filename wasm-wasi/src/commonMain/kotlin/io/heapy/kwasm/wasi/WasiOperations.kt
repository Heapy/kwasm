package io.heapy.kwasm.wasi

import io.heapy.kwasm.ExecutionTrap
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType

internal class WasiOperation(
    val type: FuncType,
    val call: suspend WasiProcess.(MemoryInstance, List<Value>) -> List<Value>,
)

internal typealias WasiOperations = MutableMap<String, WasiOperation>

/** Share one errno boundary across all Preview 1 operations that return an errno. */
internal fun WasiOperations.errno(
    name: String,
    vararg parameters: ValType,
    body: suspend WasiProcess.(GuestMemory, List<Value>) -> WasiErrno,
) {
    val type = FuncType(parameters.toList(), listOf(ValType.I32))
    val operation = WasiOperation(type) { memory, arguments ->
        val errno = try {
            body(GuestMemory(memory), arguments)
        } catch (failure: WasiFileSystemException) {
            failure.errno
        } catch (_: ExecutionTrap) {
            WasiErrno.FAULT
        }
        listOf(Value.I32(errno.code))
    }
    check(put(name, operation) == null) { "duplicate WASI import $name" }
}

internal fun i32(arguments: List<Value>, index: Int): Int =
    (arguments[index] as Value.I32).v

internal fun i64(arguments: List<Value>, index: Int): Long =
    (arguments[index] as Value.I64).v

internal fun ptr(arguments: List<Value>, index: Int): Long =
    i32(arguments, index).toUInt().toLong()

internal fun size(arguments: List<Value>, index: Int): Int {
    val value = i32(arguments, index).toUInt()
    if (value > Int.MAX_VALUE.toUInt()) fail(WasiErrno.OVERFLOW)
    return value.toInt()
}

internal fun signedFileSize(
    value: ULong,
    overflowErrno: WasiErrno,
): Long {
    if (value > Long.MAX_VALUE.toULong()) fail(overflowErrno)
    return value.toLong()
}

internal fun checkedAdd(left: Long, right: Long): Long {
    if (right > 0 && left > Long.MAX_VALUE - right) fail(WasiErrno.OVERFLOW)
    if (right < 0 && left < Long.MIN_VALUE - right) fail(WasiErrno.OVERFLOW)
    return left + right
}

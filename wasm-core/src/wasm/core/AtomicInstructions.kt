package io.heapy.kwasm

import io.heapy.kwasm.binary.AtomicKind.*
import io.heapy.kwasm.binary.Instr.Atomic
import io.heapy.kwasm.binary.ValType

internal class AtomicWait(val memory: MemoryInstance, val address: Long, val timeoutNanos: Long, val width: Int)

/**
 * The Store has one execution owner. No poll, callback or suspension is allowed
 * between reading and writing the word, or between comparing and parking a waiter.
 */
internal fun executeAtomic(instance: Instance, instruction: Atomic): AtomicWait? {
    val op = instruction.operation
    // Each owner runs one instruction to completion. The resulting total
    // order also satisfies acquire/release. A spin hint cannot force a turn.
    if (op.kind == FENCE || op.kind == PAUSE) return null
    val store = instance.store
    val stack = store.stack.values
    val memory = instance.memories[instruction.memoryIndex]
    val wide = op.valueType == ValType.I64
    val timeout = if (op.kind == WAIT) stack.removeLastI64() else 0L
    val value = when {
        op.kind == LOAD -> 0L
        wide -> stack.removeLastI64()
        else -> stack.removeLastI32().toUInt().toLong()
    }
    val expected = when {
        op.kind != COMPARE_EXCHANGE -> 0L
        wide -> stack.removeLastI64()
        else -> stack.removeLastI32().toLong()
    }
    val addr = effectiveAddress(popIndex(stack, memory.indexType), instruction.offset)
    val bytes = op.bytes
    if (addr and (bytes - 1).toLong() != 0L) throw ExecutionTrap(TrapKind.UNALIGNED_ATOMIC)
    if (op.kind == WAIT && !memory.shared) throw ExecutionTrap(TrapKind.EXPECTED_SHARED_MEMORY)
    if (op.kind == STORE) {
        memory.putAtomic(addr, bytes, value)
        return null
    }
    // A notify also checks the four-byte range, including for count zero or unshared memory.
    val old = when (bytes) {
        1 -> memory.loadByte(addr).toLong()
        2 -> memory.loadU16(addr).toLong()
        4 -> memory.loadI32(addr).toUInt().toLong()
        else -> memory.loadI64(addr)
    }
    when (op.kind) {
        NOTIFY -> {
            stack.addLastI32(store.threadGroup?.notify(memory, addr, value) ?: 0)
            return null
        }
        WAIT -> {
            when {
                old != value -> stack.addLastI32(1)
                timeout == 0L -> stack.addLastI32(2)
                else -> return AtomicWait(memory, addr, timeout, bytes)
            }
            return null
        }
        LOAD -> Unit
        COMPARE_EXCHANGE -> {
            val mask = -1L ushr (64 - bytes * 8)
            if (old == expected and mask) memory.putAtomic(addr, bytes, value)
        }
        else -> memory.putAtomic(addr, bytes, when (op.kind) {
            ADD -> old + value
            SUB -> old - value
            AND -> old and value
            OR -> old or value
            XOR -> old xor value
            EXCHANGE -> value
        })
    }
    if (wide) stack.addLastI64(old) else stack.addLastI32(old.toInt())
    return null
}

private fun MemoryInstance.putAtomic(addr: Long, bytes: Int, value: Long) {
    when (bytes) {
        1 -> storeByte(addr, value.toInt())
        2 -> storeI16(addr, value.toInt())
        4 -> storeI32(addr, value.toInt())
        else -> storeI64(addr, value)
    }
}

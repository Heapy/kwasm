package io.heapy.kwasm.component

import io.heapy.kwasm.ExternalValue
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ValType

internal suspend fun Activation.asyncBuiltin(op: Builtin, args: List<Value>): List<Value> {
    val scheduler = runtime.scheduler
    if (op.op == 0x0a || op.op == 0x0b) {
        val storage = if (!mayLeave || scheduler.current?.frame !== this) scratchContext else scheduler.thread.context
        if (op.op == 0x0a) return i32(storage[op.slot])
        storage[op.slot] = args.single().i32()
        return emptyList()
    }
    if (!mayLeave) trap("invalid canonical call during transfer")
    when (op.op) {
        0x05, 0x09 -> {
            val task = scheduler.thread.task
            if (task.frame !== this || !task.def.options.async) trap("not an asynchronous task")
            if (op.op == 0x05) task.resolve(null) else {
                val expected = task.def.options
                val type = checkNotNull(op.data)
                if (!type.equivalent(task.def.type.result) || op.options.encoding != expected.encoding ||
                    op.options.memory?.let { (core(it) as ExternalValue.Memory).memory } !==
                    expected.memory?.let { (core(it) as ExternalValue.Memory).memory }
                ) trap("task.return type or options mismatch")
                task.resolve(CanonicalABI(task.scope, op.options).lift(type, args, 16))
            }
        }
        0x06, 0x0d -> return subtask(op, args.single().i32())
        in 0x0e..0x1b -> return channel(op, args)
        in 0x1f..0x23 -> return waitable(op, args)
        0x24 -> {
            if (pressure >= 65535) trap("backpressure overflow")
            pressure++
        }
        0x25 -> {
            if (pressure == 0) trap("backpressure underflow")
            pressure--
        }
        0x0c, in 0x26..0x2d -> return threadOp(op, args)
        else -> trap("invalid channel operation ${op.op}")
    }
    return emptyList()
}

private fun Activation.threadOp(op: Builtin, args: List<Value>): List<Value> {
    val scheduler = runtime.scheduler
    val thread = scheduler.thread
    if (thread.frame !== this) trap("foreign component thread")
    when (op.op) {
        0x26 -> return i32(thread.index)
        0x27 -> {
            val table = (core(checkNotNull(op.table)) as ExternalValue.Table).table
            val offset = args[0].bits()
            if (offset !in 0..Int.MAX_VALUE.toLong()) trap("thread table index out of bounds")
            val ref = table.get(offset.toInt()) as? Value.Ref.Func ?: trap("thread entry is not a function")
            val address = ref.owner?.functionAddress(ref.index) ?: trap("null thread entry")
            if (address.type.params != listOf(ValType.I32) || address.type.results.isNotEmpty()) trap("wrong thread entry type")
            if (threads.size >= runtime.limits.maxTasks) return i32(-1)
            val child = GuestThread(thread.task, address, args[1].i32())
            if (!scheduler.add(child)) {
                child.exit()
                return i32(-1)
            }
            return i32(child.index)
        }
        0x0c, 0x29 -> {
            thread.suspended = op.op == 0x29
            thread.pause()
        }
        else -> {
            val other = threads[args.single().i32()] ?: trap("unknown component thread")
            if (other === thread) trap("cannot switch to the current thread")
            if (op.op == 0x28 || op.op == 0x2a || op.op == 0x2b) {
                if (!other.suspended) trap("thread is not suspended")
                other.suspended = false
                if (op.op == 0x28) return emptyList()
            }
            if (other.ready()) scheduler.promote(other)
            thread.suspended = op.op == 0x2a || op.op == 0x2c
            thread.pause()
        }
    }
}

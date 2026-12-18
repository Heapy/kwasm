package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.ir.I32Op
import io.heapy.kwasm.ir.I32Plan
import io.heapy.kwasm.ir.I32Scope
import io.heapy.kwasm.ir.I32Target
import kotlin.jvm.JvmInline

/** A slow exit publishes ordinary guest frames before the dispatcher reuses the workspace. */
internal fun I32Plan.execute(store: Store, frame: GuestCallFrame): Boolean {
    val workspace = store.code.i32
    val slots = workspace.slots
    val limits = store.config.limits
    // The root's locals are already live. Every planned self-call must
    // fit in the remaining budget even when its frame stays in scratch.
    val localDepth = when {
        !recursive -> 1
        locals == 0 -> workspace.callers.size
        else -> minOf(workspace.callers.size, 1 + (limits.maxLocalStackSlots - store.stack.locals.size) / locals)
    }
    val depthLimit = minOf(
        localDepth,
        limits.maxFrames - store.stack.frames.size + 1,
        (limits.maxValueStackSlots - store.stack.values.size) / (stride - locals),
    )
    if (depthLimit < 1) return false
    val enabled = store.config.checkpointMode == CheckpointMode.Enabled
    if (enabled && store.meter.remaining <= frameCost) return false
    for (i in 0 until locals) slots[i] = store.stack.locals.getI32(frame.localsBase + i)
    val memory = if (usesMemory) frame.instance.memories[0] else null
    val interval = store.config.checkpointInterval
    val signals = store.controller.signals
    val initial = interval - store.meter.remaining
    val exit = if (!recursive) {
        runLeaf(slots, workspace.callers, signals, initial, memory, enabled)
    } else {
        // Bound the instructions in the chain of returns after the last call checkpoint.
        val depth = if (enabled) minOf(depthLimit, (interval - 1) / frameCost) else depthLimit
        if (enabled) {
            run(slots, workspace.callers, signals, initial, memory, depth, checkpoints = true, calls = true)
        } else {
            run(slots, workspace.callers, signals, initial, memory, depth, checkpoints = false, calls = true)
        }
    }
    if (enabled) {
        val correction = if (exit.pc < 0) 0 else sites[exit.pc].offset
        store.meter.remaining = interval - exit.charge - correction
    }
    if (exit.pc >= 0) {
        publish(store, frame, exit.depth, exit.pc)
        return false
    }
    if (frame.controls.last().kind == ControlKind.Loop) {
        for (i in 0 until locals) store.stack.locals.setI32(frame.localsBase + i, slots[i])
    } else {
        store.stack.values.addLastI32(slots[0])
    }
    return true
}

/**
 * Unboxed transfer from the slot loop. High 32 bits hold the signed charge,
 * then the scratch depth and one-based source row. Row zero means completion.
 * A completed function leaves its result in slot zero. A completed loop
 * leaves its updated locals in place. No scratch belongs to a parked frame.
 */
@JvmInline
private value class I32Exit private constructor(private val bits: Long) {
    val charge: Int get() = (bits shr 32).toInt()
    val depth: Int get() = bits.toInt() ushr 16
    val pc: Int get() = (bits.toInt() and 0xffff) - 1

    companion object {
        fun completed(charge: Int) = I32Exit(charge.toLong() shl 32)
        fun atRow(depth: Int, pc: Int, charge: Int): I32Exit {
            check(depth in 0..0xffff && pc in 0 until 0xffff)
            return I32Exit((charge.toLong() shl 32) or (depth.toLong() shl 16) or (pc + 1).toLong())
        }
    }
}

// Pass primitive arrays directly. Keeping the store, frame or workspace in the
// inner loop can spill live values on every dispatch with compressed JVM references.
private fun I32Plan.runLeaf(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    enabled: Boolean,
): I32Exit =
    run(slots, callers, signals, initial, memory, 1, checkpoints = enabled, calls = false)

/** Keep the checkpoint-free benchmark control on exactly the same instruction stream. */
@Suppress("NOTHING_TO_INLINE")
private inline fun I32Plan.run(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depthLimit: Int,
    checkpoints: Boolean,
    calls: Boolean,
): I32Exit {
    val code = code
    // Frame dimensions are invariant across all self-calls and signal polls.
    val stride = stride
    val parameters = parameters
    val locals = locals
    var charged = initial
    var pc = 0
    var base = 0
    var depth = 0
    while (true) {
        val pos = pc * I32Op.WIDTH
        val word = code[pos]
        val op = word and 255
        val dest = code[pos + 1]
        val a = code[pos + 2]
        val b = code[pos + 3]
        when (op) {
            I32Op.ENTER -> Unit
            I32Op.MOVE -> slots[base + dest] = slots[base + a]
            I32Op.CONST -> slots[base + dest] = a
            I32Op.CALL -> {
                check(calls)
                // A fused single argument goes straight to the callee unless we must publish the call.
                val argument = if (a != 0) {
                    val left = slots[base + (a and 255)]
                    val right = if (word and I32Op.IMMEDIATE != 0) b else slots[base + b]
                    executeI32Binary(a ushr 8, left, right)
                } else 0
                if (depth + 1 == depthLimit || (checkpoints && signals.pending)) {
                    if (a != 0) slots[base + dest] = argument
                    return I32Exit.atRow(depth, pc, charged)
                }
                if (checkpoints) charged = 0
                callers[depth++] = pc
                val next = base + stride
                if (a != 0) {
                    slots[next] = argument
                } else {
                    for (i in 0 until parameters) slots[next + i] = slots[base + dest + i]
                }
                for (i in parameters until locals) slots[next + i] = 0
                base = next
                pc = 0
                continue
            }
            I32Op.END_LOOP -> {
                if (dest != 0) {
                    val origin = dest - 1
                    return I32Exit.atRow(depth, origin, charged)
                }
                return I32Exit.completed(if (checkpoints) charged + (word shr I32Op.COST_SHIFT) else 0)
            }
            I32Op.RETURN -> {
                val result = if (calls && word and I32Op.BRANCH != 0) {
                    val right = if (word and I32Op.IMMEDIATE != 0) b else slots[base + b]
                    if (executeI32Binary(a ushr 8, slots[base + (a and 255)], right) == 0) {
                        pc++
                        continue
                    }
                    slots[base + dest]
                } else if (calls && dest != 0) {
                    val right = if (word and I32Op.IMMEDIATE != 0) b else slots[base + b]
                    executeI32Binary(dest, slots[base + a], right)
                } else slots[base + a]
                if (checkpoints) charged += word shr I32Op.COST_SHIFT
                if (!calls || depth == 0) {
                    slots[0] = result
                    return I32Exit.completed(charged)
                }
                val caller = callers[--depth]
                base -= stride
                slots[base + code[caller * I32Op.WIDTH + 1]] = result
                pc = caller + 1
                continue
            }
            I32Op.EXTRACT -> slots[base + dest] = (slots[base + (a and 255)] ushr (a ushr 8)) and b
            I32Op.EQZ -> slots[base + dest] = if (slots[base + dest] == 0) 1 else 0
            I32Op.SELECT -> {
                val first = base + dest
                if (slots[first + 2] == 0) slots[first] = slots[first + 1]
            }
            I32Op.JUMP, I32Op.IF_TRUE, I32Op.IF_FALSE, I32Op.TABLE -> {
                if (op == I32Op.JUMP || op == I32Op.TABLE || (slots[base + a] != 0) == (op == I32Op.IF_TRUE)) {
                    val target: Int
                    val adjustment: Int
                    if (op == I32Op.TABLE) {
                        val index = slots[base + a]
                        val choice = I32Target(code[b + if (index in 0 until dest) index else dest])
                        target = choice.row
                        adjustment = choice.adjustment
                    } else {
                        target = b
                        adjustment = word shr I32Op.COST_SHIFT
                    }
                    if (checkpoints) {
                        if (target <= pc) {
                            if (signals.pending) {
                                return I32Exit.atRow(depth, pc, charged)
                            }
                            charged = adjustment
                        } else {
                            charged += adjustment
                        }
                    }
                    pc = target
                    continue
                }
            }
            I32Op.LOAD, I32Op.STORE -> {
                val address = slots[base + if (op == I32Op.LOAD) a ushr 8 else dest]
                if (!checkNotNull(memory).tryAccessI32(slots, base + dest, address, a and 255, b)) {
                    // Replay the original source operation to report an exact trap.
                    return I32Exit.atRow(depth, pc, charged)
                }
            }
            else -> {
                val left = slots[base + (a and 255)]
                val right = when {
                    word and I32Op.IMMEDIATE == 0 -> slots[base + b]
                    a < 256 -> b
                    else -> {
                        // Only non-recursive plans combine adjacent arithmetic rows.
                        // A direct branch to the second row still executes it.
                        pc++
                        executeI32Binary(a ushr 16, slots[(a ushr 8) and 255], b)
                    }
                }
                val result = executeI32Binary(op, left, right)
                if (word and I32Op.BRANCH == 0) {
                    slots[base + dest] = result
                } else if (result != 0) {
                    if (checkpoints) {
                        if (dest <= pc) {
                            if (signals.pending) {
                                return I32Exit.atRow(depth, pc, charged)
                            }
                            charged = word shr I32Op.COST_SHIFT
                        } else {
                            charged += word shr I32Op.COST_SHIFT
                        }
                    }
                    pc = dest
                    continue
                }
            }
        }
        pc++
    }
}

/** On failure leave both slots and memory untouched for the interpreter. */
private fun MemoryInstance.tryAccessI32(
    slots: IntArray,
    slot: Int,
    address: Int,
    opcode: Int,
    displacement: Int,
): Boolean {
    val width = when (opcode) {
        0x28, 0x36 -> 4
        0x2c, 0x2d, 0x3a -> 1
        0x2e, 0x2f, 0x3b -> 2
        else -> return false
    }
    val start = address.toUInt().toLong() + displacement
    if (start + width > byteSize) return false
    val offset = start.toInt()
    val bytes = buffer
    when (opcode) {
        0x28 -> slots[slot] = bytes.readWord(offset)
        0x2c -> slots[slot] = bytes[offset].toInt()
        0x2d -> slots[slot] = bytes[offset].toInt() and 255
        0x2e -> slots[slot] = bytes.readHalfWord(offset).toShort().toInt()
        0x2f -> slots[slot] = bytes.readHalfWord(offset)
        0x36 -> bytes.writeWord(offset, slots[slot + 1])
        0x3a -> bytes[offset] = slots[slot + 1].toByte()
        0x3b -> bytes.writeHalfWord(offset, slots[slot + 1])
    }
    return true
}

/**
 * Rebuild the caller chain only when leaving the plan early. Parked callers
 * have consumed the arguments, but have not yet received the return value.
 * Their next PC is the instruction following the call. The innermost
 * frame is still before the operation that could not execute.
 */
private fun I32Plan.publish(
    store: Store,
    root: GuestCallFrame,
    depth: Int,
    pc: Int,
) {
    val slots = store.code.i32.slots
    val callers = store.code.i32.callers
    for (level in 0..depth) {
        val active = level == depth
        val site = sites[if (active) pc else callers[level]]
        val base = level * stride
        val frame = if (level == 0) root else {
            val localsBase = store.stack.locals.size
            val stackBase = store.stack.values.size
            for (i in 0 until locals) store.stack.locals.addLastI32(slots[base + i])
            val control = store.stack.acquireControl(
                ControlKind.Function, root.controls[0].body, 0, stackBase, 0, 1, 1,
            )
            store.stack.acquireFrame(
                root.instance, root.functionIndex, root.type,
                localsBase, locals, stackBase, control,
            ).also { store.stack.frames.addLast(it) }
        }
        if (level == 0) {
            for (i in 0 until locals) store.stack.locals.setI32(frame.localsBase + i, slots[i])
        }
        val operandBase = store.stack.values.size
        val height = if (active) site.height else site.height - parameters
        for (i in 0 until height) store.stack.values.addLastI32(slots[base + locals + i])
        val pos = pc * I32Op.WIDTH
        if (active && code[pos] and 255 == I32Op.IF_TRUE && code[pos + 1] != 0) {
            store.stack.values.addLastI32(slots[base + code[pos + 2]])
        }
        restoreControls(store, frame, operandBase, site.scope, if (active) site.pc else site.pc + 1)
    }
}

private fun restoreControls(store: Store, frame: GuestCallFrame, operandBase: Int, scope: I32Scope, pc: Int) {
    val parent = scope.parent
    if (parent == null) {
        frame.controls.last().pc = pc
        return
    }
    restoreControls(store, frame, operandBase, parent, scope.enteredAt + 1)
    frame.controls.addLast(
        store.stack.acquireControl(
            kind = scope.kind,
            body = scope.body,
            pc = pc,
            stackBase = operandBase + scope.base,
            parameterCount = 0,
            resultCount = scope.results,
            labelArity = if (scope.kind == ControlKind.Loop) 0 else scope.results,
        ),
    )
}

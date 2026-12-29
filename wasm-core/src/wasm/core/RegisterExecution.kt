package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Simd
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.RegisterPlan
import io.heapy.kwasm.ir.RegisterTarget
import io.heapy.kwasm.ir.Scalar
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.ScalarScope
import io.heapy.kwasm.ir.ScalarTransfer
import io.heapy.kwasm.ir.VectorBinding
import io.heapy.kwasm.ir.isI32x4Arithmetic
import io.heapy.kwasm.ir.pureI32Binary
import io.heapy.kwasm.ir.pureI32Unary
import io.heapy.kwasm.ir.pureWideNumeric
import io.heapy.kwasm.ir.registerTag
import io.heapy.kwasm.ir.simdHalf
import io.heapy.kwasm.ir.simdScalar
import kotlin.jvm.JvmInline

private fun CheckpointSignals.refuse(reason: Rejection): Boolean {
    counters?.reject(reason)
    return false
}

/** A slow exit publishes ordinary guest frames before the dispatcher reuses the workspace. */
internal fun RegisterPlan.execute(store: Store, frame: GuestCallFrame): Boolean {
    val workspace = store.code.registers
    val slots = workspace.slots
    val limits = store.config.limits
    val control = frame.controls.last()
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
        (limits.maxValueStackSlots - control.stackBase) / peak,
    )
    val signals = store.controller.signals
    if (depthLimit < 1) return signals.refuse(Rejection.Depth)
    val memory = if (usesMemory) frame.instance.memories[0] else null
    // A cached i32 plan may be reused after memory.grow changed the backing storage.
    if (memory != null && !memory.contiguous) return signals.refuse(Rejection.Storage)
    val enabled = store.config.checkpointMode == CheckpointMode.Enabled
    if (enabled && store.meter.remaining <= frameCost) {
        signals.counters?.rejectShortSlice(store, frameCost)
        return false
    }
    if (globalCount != 0 && !readGlobals(slots, frame.instance)) return signals.refuse(Rejection.Globals)
    readLocals(slots, store.stack.locals, frame.localsBase, locals)
    // The peak already includes an isolated loop's incoming operands. Leave the unrelated
    // prefix on the guest stack, including references that must stay visible to the host.
    if (control.parameterCount != 0) {
        val stack = store.stack.values
        for (i in 0 until control.parameterCount) {
            val source = control.stackBase + i
            if (mixed) slots.readRegister(locals + i, stride, stack, source, vectors)
            else slots[locals + i] = stack.getI32(source)
        }
        stack.truncate(control.stackBase)
    }
    val interval = store.config.checkpointInterval
    val initial = interval - store.meter.remaining
    // Bound the instructions in the chain of returns after the last call checkpoint.
    val depth = if (enabled && recursive) minOf(depthLimit, (interval - 1) / frameCost) else depthLimit
    val meter = if (store.config.fuelEnabled) store.meter else null
    // Self-calls and isolated loops charge the same enclosing function until publication.
    val owner = signals.counters?.owner(frame)
    workspace.entries++
    // Metered leaves specialize on slot width. In the unmetered i32 loop a constant
    // null owner removes the counter check from every backedge and self-call.
    val exit = when {
        vectors -> runVectors(slots, workspace.callers, signals, initial, memory, depth, enabled, meter, owner)
        meter != null && recursive ->
            runMeteredRecursive(slots, workspace.callers, signals, initial, memory, depth, meter, owner)
        meter != null && mixed -> runMeteredWideLeaf(slots, workspace.callers, signals, initial, memory, meter, owner)
        meter != null -> runMeteredLeaf(slots, workspace.callers, signals, initial, memory, meter, owner)
        mixed -> runMixed(slots, workspace.callers, signals, initial, memory, depth, enabled, owner)
        !recursive && owner != null ->
            runProfiledLeaf(slots, workspace.callers, signals, initial, memory, enabled, owner)
        !recursive -> runLeaf(slots, workspace.callers, signals, initial, memory, enabled)
        owner != null -> runProfiledRecursive(slots, workspace.callers, signals, initial, memory, depth, enabled, owner)
        enabled -> runRecursive(slots, workspace.callers, signals, initial, memory, depth)
        else -> runRecursiveWithoutCheckpoints(slots, workspace.callers, signals, initial, memory, depth)
    }
    if (enabled) {
        val correction = if (exit.pc < 0) 0 else sites[exit.pc].offset
        store.meter.remaining = interval - exit.charge - correction
    }
    if (globalCount != 0) writeGlobals(slots, frame.instance)
    if (exit.pc >= 0) {
        workspace.exits++
        publish(store, frame, exit.depth, exit.pc)
        return false
    }
    val loop = control.kind == ControlKind.Loop
    if (loop) writeLocals(store, frame, slots)
    pushResults(store.stack.values, slots, loop)
    return true
}

/**
 * The call checkpoint and capacity checks have run. Only a cached, acyclic plan
 * without memory accesses or global writes can run here. Keep the arguments and
 * countdown intact until success, so a failed guard or a trap can replay normally.
 */
internal fun RegisterPlan.tryDirectCall(instance: Instance, base: Int, function: Int, body: List<Instr>): Boolean {
    val store = instance.store
    if (!directCall) return false
    val config = store.config
    val meter = store.meter
    val enabled = config.checkpointMode == CheckpointMode.Enabled
    if (config.listener != null || meter.costs != null || enabled && meter.remaining <= frameCost ||
        peak > config.limits.maxValueStackSlots - base
    ) return false
    val workspace = store.code.registers
    val slots = workspace.slots
    val values = store.stack.values
    val signals = store.controller.signals
    if (globalCount != 0 && !readGlobals(slots, instance)) return false
    readLocals(slots, values, base, parameters)
    workspace.entries++
    val exit = if (mixed) {
        for (i in parameters until locals) slots.setWide(i, stride, 0)
        runMixed(slots, workspace.callers, signals, 0, null, 1, enabled, null)
    } else {
        for (i in parameters until locals) slots[i] = 0
        runLeaf(slots, workspace.callers, signals, 0, null, enabled)
    }
    if (exit.pc >= 0) {
        workspace.exits++
        return false
    }
    if (enabled) meter.remaining -= exit.charge
    signals.counters?.regions?.direct(instance, function, body, exit.charge, RegionTier.Register)
    values.truncate(base)
    pushResults(values, slots, loop = false)
    return true
}

private fun RegisterPlan.pushResults(values: RuntimeValueStack, slots: IntArray, loop: Boolean) {
    val results = signature.results
    val start = if (!loop && results.size == 1) 0 else locals
    if (mixed) {
        for (i in results.indices) values.pushRegister(results[i].registerTag, slots, start + i, stride)
    } else {
        for (i in results.indices) values.addLastI32(slots[start + i])
    }
}

private fun RegisterPlan.readGlobals(slots: IntArray, instance: Instance): Boolean {
    // Two imports can designate one mutable cell. Plans are shared across
    // instances, so a check at compilation time would be insufficient.
    if (instance.imports.aliases.globals.isNotEmpty()) return false
    for (i in 0 until globalCount) {
        val binding = global(i)
        val slot = globalBase + i
        val global = instance.globals[binding.index]
        when (val value = global.value) {
            is Value.I32 -> slots[slot] = value.v
            is Value.I64 -> slots.setWide(slot, stride, value.v)
            is Value.F32 -> slots[slot] = value.v.toRawBits()
            is Value.F64 -> slots.setWide(slot, stride, value.v.toRawBits())
            is Value.V128 -> {
                slots.setWide(slot, stride, value.word(0))
                slots.setWide(slot + 2 * stride, stride, value.word(8))
            }
            else -> error("invalid numeric global")
        }
    }
    return true
}

private fun RegisterPlan.writeGlobals(slots: IntArray, instance: Instance) {
    for (i in 0 until globalCount) {
        val binding = global(i)
        if (!binding.written) continue
        val slot = globalBase + i
        val global = instance.globals[binding.index]
        when (val old = global.value) {
            is Value.I32 -> if (old.v != slots[slot]) global.set(Value.I32(slots[slot]))
            is Value.I64 -> {
                val bits = slots.wide(slot, stride)
                if (old.v != bits) global.set(Value.I64(bits))
            }
            is Value.F32 -> if (old.v.toRawBits() != slots[slot]) global.set(Value.F32(Float.fromBits(slots[slot])))
            is Value.F64 -> {
                val bits = slots.wide(slot, stride)
                if (old.v.toRawBits() != bits) global.set(Value.F64(Double.fromBits(bits)))
            }
            is Value.V128 -> {
                val low = slots.wide(slot, stride)
                val high = slots.wide(slot + 2 * stride, stride)
                if (old.word(0) != low || old.word(8) != high) global.set(vector(low, high))
            }
            else -> error("invalid numeric global")
        }
    }
}

private fun IntArray.wide(slot: Int, stride: Int): Long =
    (this[slot + stride].toLong() shl 32) or this[slot].toUInt().toLong()

private fun IntArray.setWide(slot: Int, stride: Int, value: Long) {
    this[slot] = value.toInt()
    this[slot + stride] = (value ushr 32).toInt()
}

@Suppress("NOTHING_TO_INLINE")
private inline fun IntArray.readI32(base: Int, slot: Int, acc: Long): Int =
    if (HAS_REGISTER_ACCUMULATOR && slot == RegisterOp.ACC) acc.toInt() else this[base + slot]

@Suppress("NOTHING_TO_INLINE")
private inline fun IntArray.readWide(base: Int, slot: Int, stride: Int, acc: Long): Long =
    if (HAS_REGISTER_ACCUMULATOR && slot == RegisterOp.ACC) acc else wide(base + slot, stride)

private fun IntArray.pairI32(base: Int, word: Int, a: Int, b: Int, acc: Long): Int {
    val x = readI32(base, a and 255, acc)
    val y = (a ushr 8) and 255
    val z = (a ushr 16) and 255
    val twoLiterals = y == RegisterOp.LITERAL && z == RegisterOp.LITERAL
    val right = when {
        twoLiterals -> b.toShort().toInt()
        y == RegisterOp.LITERAL -> b
        else -> readI32(base, y, acc)
    }
    val inner = pureI32Binary(a ushr 24, x, right)
    val other = when {
        twoLiterals -> b shr 16
        z == RegisterOp.LITERAL -> b
        else -> this[base + z]
    }
    val reverse = word and RegisterOp.REVERSE != 0
    return pureI32Binary(
        word ushr (RegisterOp.PAYLOAD_SHIFT + 8), if (reverse) other else inner, if (reverse) inner else other,
    )
}

private fun IntArray.chainWide(base: Int, stride: Int, word: Int, a: Int, b: Int, acc: Long): Long {
    val x = readWide(base, a and 255, stride, acc)
    val right = (a ushr 8) and 255
    val y = if (right == (a and 255)) x else readWide(base, right, stride, acc)
    // Only the first operator can consume the preceding row's accumulator.
    val z = wide(base + ((a ushr 16) and 255), stride)
    val inner = pureWideNumeric(a ushr 24, x, y)
    val reverse = word and RegisterOp.REVERSE != 0
    val pair = pureWideNumeric(
        word ushr (RegisterOp.PAYLOAD_SHIFT + 8), if (reverse) z else inner, if (reverse) inner else z,
    )
    if (b == 0) return pair
    val other = wide(base + (b and 255), stride)
    val lastOnRight = b and RegisterOp.REVERSE_LAST != 0
    return pureWideNumeric(
        (b ushr 8) and 0xffff, if (lastOnRight) other else pair, if (lastOnRight) pair else other,
    )
}

private fun IntArray.readRegister(slot: Int, stride: Int, values: RuntimeValueStack, src: Int, vectors: Boolean) {
    if (vectors && values.isVector(src)) {
        setWide(slot, stride, values.vectorLow(src))
        setWide(slot + 2 * stride, stride, values.vectorHigh(src))
    } else setWide(slot, stride, values.numericBits(src))
}

private fun RuntimeValueStack.pushRegister(tag: Byte, slots: IntArray, slot: Int, stride: Int) {
    val low = slots.wide(slot, stride)
    if (tag == Scalar.V128) addLastV128(low, slots.wide(slot + 2 * stride, stride))
    else addLastNumericBits(tag, low)
}

private fun RegisterPlan.readLocals(slots: IntArray, values: RuntimeValueStack, base: Int, count: Int) {
    if (retained != null) {
        for (i in 0 until count) {
            if (i in retained) continue
            if (mixed) slots.readRegister(i, stride, values, base + i, vectors)
            else slots[i] = values.getI32(base + i)
        }
    } else if (mixed) {
        for (i in 0 until count) slots.readRegister(i, stride, values, base + i, vectors)
    } else {
        for (i in 0 until count) slots[i] = values.getI32(base + i)
    }
}

private fun RegisterPlan.writeLocals(store: Store, frame: GuestCallFrame, slots: IntArray) {
    if (vectors) {
        val stack = store.stack.locals
        for (i in 0 until locals) {
            if (retained != null && i in retained) continue
            val index = frame.localsBase + i
            val low = slots.wide(i, stride)
            if (stack.isVector(index)) stack.setV128(index, low, slots.wide(i + 2 * stride, stride))
            else stack.setNumericBits(index, low)
        }
    } else if (retained != null) {
        for (i in 0 until locals) {
            if (i in retained) continue
            val bits = if (mixed) slots.wide(i, stride) else slots[i].toLong()
            store.stack.locals.setNumericBits(frame.localsBase + i, bits)
        }
    } else if (mixed) {
        for (i in 0 until locals) store.stack.locals.setNumericBits(frame.localsBase + i, slots.wide(i, stride))
    } else {
        for (i in 0 until locals) store.stack.locals.setI32(frame.localsBase + i, slots[i])
    }
}

/**
 * Unboxed transfer from the slot loop. High 32 bits hold the signed charge,
 * then the scratch depth and one-based source row. Row zero means completion.
 * A single function result uses slot zero. All other results follow the locals in declaration order.
 * A completed loop leaves its updated locals in place. No scratch belongs to a parked frame.
 */
@JvmInline
private value class RegisterExit private constructor(private val bits: Long) {
    val charge: Int get() = (bits shr 32).toInt()
    val depth: Int get() = bits.toInt() ushr 16
    val pc: Int get() = (bits.toInt() and 0xffff) - 1

    companion object {
        fun completed(charge: Int) = RegisterExit(charge.toLong() shl 32)
        fun atRow(depth: Int, pc: Int, charge: Int): RegisterExit {
            check(depth in 0..0xffff && pc in 0 until 0xffff)
            return RegisterExit((charge.toLong() shl 32) or (depth.toLong() shl 16) or (pc + 1).toLong())
        }
    }
}

/** A return needs both the next PC and a result register. Keep them in one scratch word. */
@JvmInline
private value class RegisterCaller(val bits: Int) {
    constructor(pc: Int, register: Int) : this((pc shl 8) or register)
    val pc: Int get() = bits ushr 8
    val register: Int get() = bits and 255
}

// Pass primitive arrays directly. Keeping the store, frame or workspace in the
// inner loop can spill live values on every dispatch with compressed JVM references.
private fun RegisterPlan.runLeaf(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    enabled: Boolean,
): RegisterExit =
    run(slots, callers, signals, initial, memory, 1, checkpoints = enabled, calls = false,
        wide = false, vectorSlots = false, meter = null, owner = null)

private fun RegisterPlan.runProfiledLeaf(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    enabled: Boolean,
    owner: FunctionCounters,
): RegisterExit =
    run(slots, callers, signals, initial, memory, 1, checkpoints = enabled, calls = false,
        wide = false, vectorSlots = false, meter = null, owner = owner)

private fun RegisterPlan.runMeteredLeaf(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    meter: ExecutionMeter,
    owner: FunctionCounters?,
): RegisterExit =
    run(slots, callers, signals, initial, memory, 1, checkpoints = true, calls = false,
        wide = false, vectorSlots = false, meter = meter, owner = owner)

private fun RegisterPlan.runMeteredWideLeaf(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    meter: ExecutionMeter,
    owner: FunctionCounters?,
): RegisterExit =
    run(slots, callers, signals, initial, memory, 1, checkpoints = true, calls = false,
        wide = true, vectorSlots = false, meter = meter, owner = owner)

private fun RegisterPlan.runMeteredRecursive(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depth: Int,
    meter: ExecutionMeter,
    owner: FunctionCounters?,
): RegisterExit =
    run(slots, callers, signals, initial, memory, depth, checkpoints = true, calls = true,
        wide = mixed, vectorSlots = false, meter = meter, owner = owner)

// Let HotSpot compile the checkpoint and profiling modes separately.
private fun RegisterPlan.runProfiledRecursive(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depth: Int,
    enabled: Boolean,
    owner: FunctionCounters,
): RegisterExit =
    run(slots, callers, signals, initial, memory, depth, checkpoints = enabled, calls = true,
        wide = false, vectorSlots = false, meter = null, owner = owner)

private fun RegisterPlan.runRecursive(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depth: Int,
): RegisterExit =
    run(slots, callers, signals, initial, memory, depth, checkpoints = true, calls = true,
        wide = false, vectorSlots = false, meter = null, owner = null)

private fun RegisterPlan.runRecursiveWithoutCheckpoints(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depth: Int,
): RegisterExit =
    run(slots, callers, signals, initial, memory, depth, checkpoints = false, calls = true,
        wide = false, vectorSlots = false, meter = null, owner = null)

private fun RegisterPlan.runMixed(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depth: Int,
    enabled: Boolean,
    owner: FunctionCounters?,
): RegisterExit =
    run(slots, callers, signals, initial, memory, depth, checkpoints = enabled, calls = recursive,
        wide = true, vectorSlots = false, meter = null, owner = owner)

private fun RegisterPlan.runVectors(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depth: Int,
    enabled: Boolean,
    meter: ExecutionMeter?,
    owner: FunctionCounters?,
): RegisterExit =
    run(slots, callers, signals, initial, memory, depth, enabled, recursive,
        wide = true, vectorSlots = true, meter = meter, owner = owner)

/** Leave before the transfer on a pending signal or a short fuel slice. */
@Suppress("NOTHING_TO_INLINE")
private inline fun RegisterPlan.nextCharge(
    signals: CheckpointSignals,
    meter: ExecutionMeter?,
    pc: Int,
    charged: Int,
    frames: Int,
): Int = when {
    signals.pending -> {
        signals.counters?.reject(Rejection.Signal)
        -1
    }
    meter == null -> 0
    else -> meter.tryRegisterCheckpoint(charged + sites[pc].after, frames * frameCost).also {
        if (it < 0) signals.counters?.reject(Rejection.Fuel)
    }
}

/** Keep all arguments explicit. Default arguments duplicate the entire inlined loop in a JVM stub. */
@Suppress("NOTHING_TO_INLINE")
private inline fun RegisterPlan.run(
    slots: IntArray,
    callers: IntArray,
    signals: CheckpointSignals,
    initial: Int,
    memory: MemoryInstance?,
    depthLimit: Int,
    checkpoints: Boolean,
    calls: Boolean,
    wide: Boolean,
    vectorSlots: Boolean,
    meter: ExecutionMeter?,
    owner: FunctionCounters?,
): RegisterExit {
    val code = code
    // Frame dimensions are invariant across all self-calls and signal polls.
    val stride = stride
    val frameWords = if (vectorSlots) 4 * stride else if (wide) 2 * stride else stride
    val parameters = parameters
    val locals = locals
    // Explicit null guards keep the old Long out of a boxed postfix-increment result.
    val counters = if (vectorSlots) signals.counters else null
    val vectorTraffic = if (counters?.traceVectorMemory == true) counters else null
    var charged = initial
    var pc = 0
    var base = 0
    var depth = 0
    // The accumulator is live only on a proven fallthrough edge with no observable exit.
    var acc = 0L
    while (true) {
        val pos = pc * RegisterOp.WIDTH
        val word = code[pos]
        val op = word and 255
        val dest = word shr RegisterOp.PAYLOAD_SHIFT
        val a = code[pos + 1]
        val b = code[pos + 2]
        when (op) {
            ScalarOp.MOVE -> {
                slots[base + dest] = slots[base + a]
                if (wide) slots[base + dest + stride] = slots[base + a + stride]
                if (vectorSlots) slots.copyUpper(base + a, base + dest, stride)
            }
            ScalarOp.CONST -> {
                slots[base + dest] = a
                if (wide) slots[base + dest + stride] = b
            }
            ScalarOp.NUMERIC -> {
                check(wide)
                val left = slots.wide(base + (a and 255), stride)
                val right = slots.wide(base + b, stride)
                slots.setWide(base + dest, stride, pureWideNumeric(a ushr 8, left, right))
            }
            RegisterOp.ACC_I32 -> {
                check(HAS_REGISTER_ACCUMULATOR)
                val left = slots.readI32(base, a and 255, acc)
                val right = if (word and ScalarOp.IMMEDIATE != 0) b else slots.readI32(base, b, acc)
                val result = pureI32Binary(a ushr 8, left, right)
                if (dest == RegisterOp.ACC) acc = result.toLong()
                else slots[base + dest] = result
            }
            RegisterOp.ACC_WIDE -> {
                check(HAS_REGISTER_ACCUMULATOR && wide)
                val left = slots.readWide(base, a and 255, stride, acc)
                val right = slots.readWide(base, b, stride, acc)
                val result = pureWideNumeric(a ushr 8, left, right)
                if (dest == RegisterOp.ACC) acc = result
                else slots.setWide(base + dest, stride, result)
            }
            RegisterOp.PAIR_I32 -> {
                check(HAS_REGISTER_SUPERINSTRUCTIONS)
                val result = slots.pairI32(base, word, a, b, acc)
                val slot = dest and 255
                if (HAS_REGISTER_ACCUMULATOR && slot == RegisterOp.ACC) acc = result.toLong()
                else slots[base + slot] = result
            }
            RegisterOp.CHAIN_WIDE -> {
                check(HAS_REGISTER_SUPERINSTRUCTIONS && wide)
                val result = slots.chainWide(base, stride, word, a, b, acc)
                val slot = dest and 255
                if (HAS_REGISTER_ACCUMULATOR && slot == RegisterOp.ACC) acc = result
                else slots.setWide(base + slot, stride, result)
            }
            RegisterOp.LOAD_TREE -> {
                check(HAS_REGISTER_SUPERINSTRUCTIONS && wide)
                val mem = checkNotNull(memory)
                val start = slots[base + (a and 255)]
                if (start < 0 || start > mem.byteSize - (1 shl (a ushr 30))) {
                    signals.counters?.reject(Rejection.Range)
                    return RegisterExit.atRow(depth, pc, charged)
                }
                val result = mem.buffer.loadTree(slots, base, stride, word, a, b, start)
                val slot = dest and 255
                if (HAS_REGISTER_ACCUMULATOR && slot == RegisterOp.ACC) acc = result
                else slots.setWide(base + slot, stride, result)
            }
            RegisterOp.PAIR_LOAD -> {
                check(HAS_REGISTER_SUPERINSTRUCTIONS)
                val address = slots[base + ((a ushr 8) and 255)]
                if (!checkNotNull(memory).tryLoadPair(slots, base + dest, stride, address, a, b)) {
                    signals.counters?.reject(Rejection.Range)
                    return RegisterExit.atRow(depth, pc, charged)
                }
            }
            RegisterOp.LOAD_I32, RegisterOp.LOAD_WIDE -> {
                check(HAS_REGISTER_SUPERINSTRUCTIONS)
                if (!checkNotNull(memory).tryLoadNumeric(slots, base, stride, word, a, b)) {
                    signals.counters?.reject(Rejection.Range)
                    return RegisterExit.atRow(depth, pc, charged)
                }
            }
            ScalarOp.CHECKED -> {
                if (!slots.tryNumeric(base, stride, dest, a, b)) {
                    signals.counters?.reject(Rejection.Arithmetic)
                    return RegisterExit.atRow(depth, pc, charged)
                }
            }
            ScalarOp.CALL -> {
                check(calls)
                // A fused single argument goes straight to the callee unless we must publish the call.
                val argument = if (a != 0) {
                    val left = slots[base + (a and 255)]
                    val right = if (word and ScalarOp.IMMEDIATE != 0) b else slots[base + b]
                    pureI32Binary(a ushr 8, left, right)
                } else 0
                val nextCharge = when {
                    depth + 1 == depthLimit -> {
                        signals.counters?.reject(Rejection.Depth)
                        -1
                    }
                    checkpoints -> nextCharge(signals, meter, pc, charged, depth + 2)
                    else -> 0
                }
                if (nextCharge < 0) {
                    if (a != 0) slots[base + dest] = argument
                    return RegisterExit.atRow(depth, pc, charged)
                }
                if (checkpoints) charged = nextCharge
                if (owner != null) owner.entries++
                callers[depth++] = RegisterCaller(pc, dest).bits
                val next = base + frameWords
                if (a != 0) {
                    slots[next] = argument
                } else {
                    for (i in 0 until parameters) {
                        slots[next + i] = slots[base + dest + i]
                        if (wide) slots[next + stride + i] = slots[base + dest + stride + i]
                        if (vectorSlots) slots.copyUpper(base + dest + i, next + i, stride)
                    }
                }
                for (i in parameters until locals) {
                    slots[next + i] = 0
                    if (wide) slots[next + stride + i] = 0
                    if (vectorSlots) slots.setWide(next + i + 2 * stride, stride, 0)
                }
                base = next
                pc = 0
                continue
            }
            ScalarOp.END -> {
                if (a != 0) {
                    val origin = a - 1
                    return RegisterExit.atRow(depth, origin, charged)
                }
                return RegisterExit.completed(if (checkpoints) charged + dest else 0)
            }
            ScalarOp.RETURN -> {
                val result = if (calls && word and ScalarOp.BRANCH != 0) {
                    val right = if (word and ScalarOp.IMMEDIATE != 0) b else slots[base + b]
                    if (pureI32Binary((a ushr 8) and 255, slots[base + (a and 255)], right) == 0) {
                        pc++
                        continue
                    }
                    slots[base + (a ushr 16)]
                } else if (calls && a >= 256) {
                    val right = if (word and ScalarOp.IMMEDIATE != 0) b else slots[base + b]
                    pureI32Binary(a ushr 8, slots[base + (a and 255)], right)
                } else slots[base + a]
                val slot = if (word and ScalarOp.BRANCH != 0) a ushr 16 else a and 255
                val high = if (wide) slots[base + stride + slot] else 0
                if (checkpoints) charged += dest
                if (!calls || depth == 0) {
                    slots[0] = result
                    if (wide) slots[stride] = high
                    if (vectorSlots) slots.copyUpper(base + slot, 0, stride)
                    return RegisterExit.completed(charged)
                }
                val caller = RegisterCaller(callers[--depth])
                base -= frameWords
                slots[base + caller.register] = result
                if (wide) slots[base + stride + caller.register] = high
                if (vectorSlots) slots.copyUpper(base + frameWords + slot, base + caller.register, stride)
                pc = caller.pc + 1
                continue
            }
            RegisterOp.STEP, RegisterOp.COPY_BACK -> {
                val slot = a and 255
                if (HAS_REGISTER_SUPERINSTRUCTIONS && op == RegisterOp.COPY_BACK) {
                    val from = b and 255
                    val to = b ushr 8
                    slots[to] = slots[from]
                    if (wide) slots[to + stride] = slots[from + stride]
                    if (vectorSlots) slots.copyUpper(from, to, stride)
                } else {
                    slots[slot] += b
                }
                if (word and (if (slots[slot] == 0) RegisterOp.WHEN_NONZERO else RegisterOp.WHEN_ZERO) == 0) {
                    if (checkpoints) {
                        val next = nextCharge(signals, meter, pc, charged, depth + 1)
                        if (next < 0) return RegisterExit.atRow(depth, pc, charged)
                        charged = next + dest
                    }
                    if (owner != null) owner.backedges++
                    pc = a ushr 8
                    continue
                }
            }
            ScalarOp.MATCH -> {
                val value = slots[base + (a and 255)] or (1 shl (a ushr 8))
                slots[base + dest] = if ((value == b) xor (word and ScalarOp.INVERT != 0)) 1 else 0
            }
            ScalarOp.EXTRACT -> slots[base + dest] = (slots[base + (a and 255)] ushr (a ushr 8)) and b
            ScalarOp.UNARY -> slots[base + dest] = pureI32Unary(b, slots[base + a])
            RegisterOp.ROTATE_PAIR -> {
                val left = slots[base + (a and 255)].rotateLeft(b and 31)
                val right = slots[base + ((a ushr 8) and 255)].rotateLeft(b ushr 5)
                slots[base + dest] = pureI32Binary(a ushr 16, left, right)
            }
            ScalarOp.SELECT -> {
                val source = if (slots[base + b] == 0) a ushr 8 else a and 255
                slots[base + dest] = slots[base + source]
                if (wide) slots[base + dest + stride] = slots[base + source + stride]
                if (vectorSlots) slots.copyUpper(base + source, base + dest, stride)
            }
            ScalarOp.JUMP, ScalarOp.IF_TRUE, ScalarOp.IF_FALSE, ScalarOp.TABLE -> {
                if (op == ScalarOp.JUMP || op == ScalarOp.TABLE || (slots[base + (a and 255)] != 0) == (op == ScalarOp.IF_TRUE)) {
                    val target: Int
                    val adjustment: Int
                    if (op == ScalarOp.TABLE) {
                        val index = slots[base + a]
                        val choice = RegisterTarget(code[b + if (index in 0 until dest) index else dest])
                        target = choice.row
                        adjustment = choice.adjustment
                    } else {
                        target = b
                        adjustment = dest
                    }
                    if (checkpoints) {
                        if (target <= pc) {
                            val next = nextCharge(signals, meter, pc, charged, depth + 1)
                            if (next < 0) return RegisterExit.atRow(depth, pc, charged)
                            charged = next + adjustment
                        } else {
                            charged += adjustment
                        }
                    }
                    if (word and ScalarOp.TRANSFER != 0) {
                        val transfer = if (op == ScalarOp.TABLE) {
                            val index = slots[base + a]
                            code[b + dest + 1 + if (index in 0 until dest) index else dest]
                        } else a ushr 8
                        moveArguments(slots, base, ScalarTransfer(transfer))
                        if (wide) moveArguments(slots, base + stride, ScalarTransfer(transfer))
                        if (vectorSlots) {
                            moveArguments(slots, base + 2 * stride, ScalarTransfer(transfer))
                            moveArguments(slots, base + 3 * stride, ScalarTransfer(transfer))
                        }
                    }
                    if (target <= pc && owner != null) owner.backedges++
                    pc = target
                    continue
                }
            }
            ScalarOp.LOAD, ScalarOp.STORE -> {
                val address = slots[base + ((a ushr 8) and 255)]
                if (!checkNotNull(memory).tryAccess(slots, base + dest, stride, address, a, b)) {
                    // Replay the original source operation to report an exact trap.
                    signals.counters?.reject(Rejection.Range)
                    return RegisterExit.atRow(depth, pc, charged)
                }
            }
            else -> {
                if (vectorSlots && op in ScalarOp.SIMD..RegisterOp.VECTOR_KERNEL) {
                    if (op == RegisterOp.VECTOR_KERNEL) {
                        val binding = checkNotNull(kernels)[dest]
                        val mem = checkNotNull(memory)
                        when (binding) {
                            is VectorBinding.Loop -> {
                                val next = runVectorLoop(binding, slots, mem, signals, checkpoints, meter, charged, owner)
                                if (next == RANGE_EXIT) return RegisterExit.atRow(depth, pc, charged)
                                charged = next
                            }
                            is VectorBinding.Operation -> if (!binding.execute(mem, slots[base + a], b, counters)) {
                                return RegisterExit.atRow(depth, pc, charged)
                            }
                        }
                    } else {
                        val ok = tryVector(pc, slots, base, memory, op, dest, a, b)
                        if (vectorTraffic != null && op != ScalarOp.SIMD) {
                            vectorTraffic.rangeChecks++
                            if (ok) vectorTraffic.vectorBytes += if (op == ScalarOp.SIMD_MEMORY) {
                                (scopes[pc].body[sites[pc].pc] as Simd.Memory).operation.memoryBytes
                            } else 16
                        }
                        if (!ok) {
                            signals.counters?.reject(Rejection.Range)
                            return RegisterExit.atRow(depth, pc, charged)
                        }
                    }
                    pc++
                    continue
                }
                val left = slots[base + (a and 255)]
                val right = when {
                    word and ScalarOp.IMMEDIATE == 0 -> slots[base + b]
                    calls || a < 256 || word and ScalarOp.BRANCH != 0 -> b
                    else -> pureI32Binary(a ushr 16, slots[(a ushr 8) and 255], b)
                }
                val result = pureI32Binary(op, left, right)
                if (word and ScalarOp.BRANCH == 0) {
                    slots[base + dest] = result
                } else if (result != 0) {
                    val target = a ushr 8
                    if (checkpoints) {
                        if (target <= pc) {
                            val next = nextCharge(signals, meter, pc, charged, depth + 1)
                            if (next < 0) return RegisterExit.atRow(depth, pc, charged)
                            charged = next + dest
                        } else {
                            charged += dest
                        }
                    }
                    if (target <= pc && owner != null) owner.backedges++
                    pc = target
                    continue
                }
            }
        }
        pc++
    }
}

private fun IntArray.copyUpper(from: Int, to: Int, stride: Int) {
    this[to + 2 * stride] = this[from + 2 * stride]
    this[to + 3 * stride] = this[from + 3 * stride]
}

/** Keep vector dispatch out of the scalar loop. Only the bounded 32-bit memory is planned. */
private fun RegisterPlan.tryVector(
    pc: Int,
    slots: IntArray,
    base: Int,
    memory: MemoryInstance?,
    op: Int,
    payload: Int,
    a: Int,
    b: Int,
): Boolean {
    val dest = base + (payload and 255)
    val stride = stride
    val x = base + (a and 255)
    val y = base + ((a ushr 8) and 255)
    if (op == ScalarOp.SIMD) {
        if (isI32x4Arithmetic(b)) {
            // Operate directly on the four independent i32 register banks.
            for (lane in 0..3) {
                val offset = lane * stride
                slots[dest + offset] = combineI32(b, slots[x + offset], slots[y + offset])
            }
        } else {
            val ins = scopes[pc].body[sites[pc].pc] as Simd
            if (ins is Simd.Constant) {
                slots.setWide(dest, stride, ins.low)
                slots.setWide(dest + 2 * stride, stride, ins.high)
            } else {
                val z = base + (a ushr 16)
                val a0 = slots.wide(x, stride)
                val a1 = slots.wide(x + 2 * stride, stride)
                if (ins.operation.result === ValType.V128) {
                    slots.vectorResult(dest, stride, ins, a0, a1, slots.wide(y, stride), slots.wide(y + 2 * stride, stride),
                        slots.wide(z, stride), slots.wide(z + 2 * stride, stride), canonicalizeNaNs)
                } else slots.setWide(dest, stride, simdScalar(ins, a0, a1))
            }
        }
        return true
    }
    val mem = checkNotNull(memory)
    val address = slots[x].toUInt().toLong() + b
    if (op == ScalarOp.SIMD_MEMORY) {
        val ins = scopes[pc].body[sites[pc].pc] as Simd.Memory
        if (address + ins.operation.memoryBytes > mem.byteSize) return false
        simdMemory(mem, address, ins, slots.wide(y, stride), slots.wide(y + 2 * stride, stride)) { low, high ->
            slots.setWide(dest, stride, low)
            slots.setWide(dest + 2 * stride, stride, high)
        }
    } else {
        // Check the entire range before either writing memory or clobbering the address.
        if (address + 16 > mem.byteSize) return false
        val bytes = mem.buffer
        val start = address.toInt()
        when (op) {
            RegisterOp.V128_LOAD -> for (lane in 0..3) slots[dest + lane * stride] = bytes.readWord(start + lane * 4)
            RegisterOp.V128_STORE -> for (lane in 0..3) bytes.writeWord(start + lane * 4, slots[y + lane * stride])
            RegisterOp.LOAD_VECTOR -> {
                val opcode = payload ushr 8
                if (isI32x4Arithmetic(opcode)) {
                    for (lane in 0..3) {
                        val offset = lane * stride
                        slots[dest + offset] = combineI32(opcode, slots[y + offset], bytes.readWord(start + lane * 4))
                    }
                } else {
                    val ins = scopes[pc].body[sites[pc].pc + 1] as Simd
                    val z = base + (a ushr 16)
                    val lo = bytes.readDoubleWord(start)
                    val hi = bytes.readDoubleWord(start + 8)
                    when (ins.operation.inputs.size) {
                        1 -> slots.vectorResult(dest, stride, ins, lo, hi, 0, 0, 0, 0, canonicalizeNaNs)
                        2 -> slots.vectorResult(dest, stride, ins, slots.wide(y, stride), slots.wide(y + 2 * stride, stride),
                            lo, hi, 0, 0, canonicalizeNaNs)
                        3 -> slots.vectorResult(dest, stride, ins, slots.wide(y, stride), slots.wide(y + 2 * stride, stride),
                            slots.wide(z, stride), slots.wide(z + 2 * stride, stride), lo, hi, canonicalizeNaNs)
                    }
                }
            }
        }
    }
    return true
}

private fun IntArray.vectorResult(
    dest: Int, stride: Int, ins: Simd,
    a0: Long, a1: Long, b0: Long, b1: Long, c0: Long, c1: Long,
    canonicalize: Boolean,
) {
    // All inputs are captured before either half overwrites a possibly aliased register.
    setWide(dest, stride, simdHalf(ins, false, a0, a1, b0, b1, c0, c1, canonicalize))
    setWide(dest + 2 * stride, stride, simdHalf(ins, true, a0, a1, b0, b1, c0, c1, canonicalize))
}

/** Publish a result only on success. A failure is replayed with the source PC and original inputs. */
private fun IntArray.tryNumeric(base: Int, stride: Int, dest: Int, a: Int, b: Int): Boolean {
    val opcode = a ushr 8
    val first = base + (a and 255)
    val second = base + b
    return try {
        if (opcode in 0x6D..0x70) {
            this[base + dest] = executeI32Binary(opcode, this[first], this[second])
        } else {
            setWide(base + dest, stride, checkedWideNumeric(opcode, wide(first, stride), wide(second, stride)))
        }
        true
    } catch (_: ExecutionTrap) {
        false
    }
}

private fun moveArguments(slots: IntArray, base: Int, transfer: ScalarTransfer) {
    // All transfers move towards the stack base. Copying forwards preserves overlapping inputs.
    for (i in 0 until transfer.count) {
        slots[base + transfer.destination + i] = slots[base + transfer.source + i]
    }
}

/** Retain the original address until the dependent access succeeds. Both reads can be replayed. */
private fun MemoryInstance.tryLoadPair(
    slots: IntArray,
    slot: Int,
    stride: Int,
    address: Int,
    access: Int,
    offsets: Int,
): Boolean {
    val start = address.toUInt().toLong() + (offsets ushr 16)
    if (start + Int.SIZE_BYTES > byteSize) return false
    val pointer = buffer.readWord(start.toInt())
    return tryAccess(slots, slot, stride, pointer, access, offsets and 0xffff)
}

/** Read both inputs before reusing the result slot. No operation after the load can fail. */
private fun MemoryInstance.tryLoadNumeric(
    slots: IntArray,
    base: Int,
    stride: Int,
    word: Int,
    a: Int,
    b: Int,
): Boolean {
    val access = a and 0xffffff
    val register = a ushr 24
    val address = slots[base + ((access ushr 8) and 255)]
    val offset = if (register == RegisterOp.LITERAL) 0 else b
    val start = address.toUInt().toLong() + offset
    if (start + (access ushr 16) > byteSize) return false
    val bytes = buffer
    val load = access and 255
    val index = start.toInt()
    val numeric = word ushr (RegisterOp.PAYLOAD_SHIFT + 8)
    val reverse = word and RegisterOp.REVERSE != 0
    val slot = base + ((word ushr RegisterOp.PAYLOAD_SHIFT) and 255)
    if (word and 255 == RegisterOp.LOAD_I32) {
        val value = bytes.loadWord(load, index)
        val other = if (register == RegisterOp.LITERAL) b else slots[base + register]
        slots[slot] = pureI32Binary(numeric, if (reverse) other else value, if (reverse) value else other)
    } else {
        val value = bytes.loadBits(load, index)
        val other = slots.wide(base + register, stride)
        val result = pureWideNumeric(numeric, if (reverse) other else value, if (reverse) value else other)
        slots.setWide(slot, stride, result)
    }
    return true
}

/** Keep the load and all arithmetic in source order. The caller publishes only the final value. */
private fun ByteArray.loadTree(
    slots: IntArray,
    base: Int,
    stride: Int,
    word: Int,
    a: Int,
    b: Int,
    index: Int,
): Long {
    val value = loadBits(0x28 + ((word ushr 18) and 15), index)
    val peer = slots.wide(base + ((a ushr 8) and 255), stride)
    val reverse = word and RegisterOp.REVERSE != 0
    val loaded = pureWideNumeric(word ushr 24, if (reverse) peer else value, if (reverse) value else peer)
    val left = (a ushr 16) and 127
    val right = (a ushr 23) and 127
    val x = slots.wide(base + left, stride)
    val y = if (left == right) x else slots.wide(base + right, stride)
    val first = pureWideNumeric((b ushr 8) and 255, x, y)
    val last = b and RegisterOp.TREE_LOAD_LAST != 0
    val side = slots.wide(base + (b and 127), stride)
    val z = if (last) side else loaded
    val reverseSecond = word and RegisterOp.TREE_REVERSE_SECOND != 0
    val second = pureWideNumeric(
        (b ushr 16) and 255, if (reverseSecond) z else first, if (reverseSecond) first else z,
    )
    if (b ushr 24 == 0) return second
    val w = if (last) loaded else side
    val reverseThird = word and RegisterOp.TREE_REVERSE_THIRD != 0
    return pureWideNumeric(b ushr 24, if (reverseThird) w else second, if (reverseThird) second else w)
}

@Suppress("NOTHING_TO_INLINE")
private inline fun ByteArray.loadBits(opcode: Int, offset: Int): Long = when (opcode) {
    0x28, 0x2a, in 0x2c..0x2f -> loadWord(opcode, offset).toLong()
    else -> loadWide(opcode, offset)
}

/** On failure leave both slots and memory untouched for the interpreter. */
private fun MemoryInstance.tryAccess(
    slots: IntArray,
    slot: Int,
    stride: Int,
    address: Int,
    access: Int,
    displacement: Int,
): Boolean {
    val width = access ushr 16
    val start = address.toUInt().toLong() + displacement
    if (start + width > byteSize) return false
    val offset = start.toInt()
    val bytes = buffer
    when (val opcode = access and 255) {
        0x28, 0x2a, in 0x2c..0x2f -> slots[slot] = bytes.loadWord(opcode, offset)
        0x36, 0x38, 0x3e -> bytes.writeWord(offset, slots[slot])
        0x37, 0x39 -> bytes.writeDoubleWord(offset, slots.wide(slot, stride))
        0x3a, 0x3c -> bytes[offset] = slots[slot].toByte()
        0x3b, 0x3d -> bytes.writeHalfWord(offset, slots[slot])
        else -> slots.setWide(slot, stride, bytes.loadWide(opcode, offset))
    }
    return true
}

@Suppress("NOTHING_TO_INLINE")
private inline fun ByteArray.loadWord(opcode: Int, offset: Int): Int = when (opcode) {
    0x28, 0x2a -> readWord(offset)
    0x2c -> this[offset].toInt()
    0x2d -> this[offset].toInt() and 255
    0x2e -> readHalfWord(offset).toShort().toInt()
    0x2f -> readHalfWord(offset)
    else -> error("invalid word load 0x${opcode.toString(16)}")
}

private fun ByteArray.loadWide(opcode: Int, offset: Int): Long = when (opcode) {
    0x29, 0x2b -> readDoubleWord(offset)
    0x30 -> this[offset].toLong()
    0x31 -> this[offset].toLong() and 255L
    0x32 -> readHalfWord(offset).toShort().toLong()
    0x33 -> readHalfWord(offset).toLong()
    0x34 -> readWord(offset).toLong()
    0x35 -> readWord(offset).toUInt().toLong()
    else -> error("invalid wide load 0x${opcode.toString(16)}")
}

/**
 * Rebuild the caller chain only when leaving the plan early. Parked callers
 * have consumed the arguments, but have not yet received the return value.
 * Their next PC is the instruction following the call. The innermost
 * frame is still before the operation that could not execute.
 */
private fun RegisterPlan.publish(
    store: Store,
    root: GuestCallFrame,
    depth: Int,
    pc: Int,
) {
    val slots = store.code.registers.slots
    val callers = store.code.registers.callers
    for (level in 0..depth) {
        val active = level == depth
        val row = if (active) pc else RegisterCaller(callers[level]).pc
        val site = sites[row]
        val base = level * frameWords
        val frame = if (level == 0) root else {
            val localsBase = store.stack.locals.size
            val stackBase = store.stack.values.size
            if (mixed) {
                for (i in 0 until locals) {
                    val stack = store.stack.locals
                    val index = root.localsBase + i
                    val tag = if (vectors && stack.isVector(index)) Scalar.V128 else stack.numericTag(index)
                    stack.pushRegister(tag, slots, base + i, stride)
                }
            } else {
                for (i in 0 until locals) store.stack.locals.addLastI32(slots[base + i])
            }
            val control = store.stack.acquireControl(
                ControlKind.Function, root.controls[0].body, 0, stackBase, 0, 1, 1,
            )
            store.stack.acquireFrame(
                root.instance, root.functionIndex, root.type,
                localsBase, locals, stackBase, control,
            ).also { store.stack.frames.addLast(it) }
        }
        if (level == 0) writeLocals(store, frame, slots)
        val operandBase = store.stack.values.size
        val height = if (active) site.height else site.height - parameters
        if (mixed) {
            for (i in 0 until height) {
                store.stack.values.pushRegister(operandTag(site, i), slots, base + operand(site, i), stride)
            }
        } else {
            for (i in 0 until height) store.stack.values.addLastI32(slots[base + operand(site, i)])
        }
        restoreControls(store, frame, operandBase, scopes[row], if (active) site.pc else site.pc + 1)
    }
}

private fun restoreControls(store: Store, frame: GuestCallFrame, operandBase: Int, scope: ScalarScope, pc: Int) {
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
            parameterCount = scope.parameters,
            resultCount = scope.results,
            labelArity = scope.labelArity,
        ),
    )
}

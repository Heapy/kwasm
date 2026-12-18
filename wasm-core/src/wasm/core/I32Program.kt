package io.heapy.kwasm

/**
 * Runs a closed i32 function or loop without touching the boxed API between operations.
 * Scratch storage belongs to the store, under the same execution gate as its stacks.
 * A slow exit publishes ordinary guest frames before the normal dispatcher takes over.
 */
internal class I32Program(
    private val code: IntArray,
    private val sites: Array<I32Site>,
    private val parameters: Int,
    private val locals: Int,
    private val stride: Int,
    depthLimit: Int,
    checkpointInterval: Int,
    private val frameCost: Int,
    private val usesMemory: Boolean,
    private val recursive: Boolean,
    private val tables: Array<IntArray>,
) {
    // Each call and each backward edge polls and resets the countdown.
    // Between two polls a path can traverse each row at most once per
    // active frame, unwinding up to depthLimit frames without another call.
    private val checkedDepth = if (frameCost == 0) {
        depthLimit
    } else {
        minOf(depthLimit, (checkpointInterval - 1) / frameCost)
    }
    private val slots = IntArray(stride * depthLimit)
    private val callers = IntArray(depthLimit)
    val storageWords: Int = code.size + slots.size + callers.size + tables.sumOf { it.size }

    // The final source site always belongs to the root, even for nested
    // blocks. Classify just once, before the plan enters the store cache.
    private val readOnlyFunction = USE_SEPARATE_I32_READ_LOOP && usesMemory && !recursive &&
        sites.last().scope.kind == ControlKind.Function &&
        (code.indices step I32Op.WIDTH).none { code[it] and 255 == I32Op.STORE }

    fun execute(store: Store, frame: GuestCallFrame): Boolean {
        val limits = store.config.limits
        // The root's locals are already live. Every planned self-call must
        // fit in the remaining budget even when its frame stays in scratch.
        val localDepth = if (recursive && locals != 0) {
            minOf(callers.size, 1 + (limits.maxLocalStackSlots - store.stack.locals.size) / locals)
        } else callers.size
        val depthLimit = minOf(
            localDepth,
            limits.maxFrames - store.stack.frames.size + 1,
            (limits.maxValueStackSlots - store.stack.values.size) / (stride - locals),
        )
        if (depthLimit < 1) return false
        val enabled = store.config.checkpointMode == CheckpointMode.Enabled
        if (enabled && (checkedDepth == 0 || store.instructionsUntilCheckpoint <= frameCost)) return false
        for (i in 0 until locals) slots[i] = store.stack.locals.getI32(frame.localsBase + i)
        val memory = if (usesMemory) frame.instance.memories[0] else null
        if (!recursive && !usesMemory) return runArithmetic(store, frame, enabled)
        if (USE_SEPARATE_I32_READ_LOOP && readOnlyFunction) return runReading(store, frame, memory, enabled)
        return if (enabled) {
            run(store, frame, memory, minOf(checkedDepth, depthLimit), checkpoints = true, calls = true)
        } else {
            run(store, frame, memory, depthLimit, checkpoints = false, calls = true)
        }
    }

    // Whole functions that only read memory use absolute slots. Keep this
    // loop separate from arithmetic-only plans and the general dispatcher
    // for recursive calls, stores and memory loops with outer branch targets.
    // The memory array is refreshed on each invocation, including after growth.
    private fun runReading(store: Store, frame: GuestCallFrame, memory: MemoryInstance?, enabled: Boolean): Boolean =
        if (enabled) {
            run(store, frame, memory, 1, checkpoints = true, calls = false)
        } else {
            run(store, frame, memory, 1, checkpoints = false, calls = false)
        }

    // Share one arithmetic dispatcher across checkpoint modes. Expanding
    // the whole loop twice here makes HotSpot compilation less predictable.
    private fun runArithmetic(store: Store, frame: GuestCallFrame, enabled: Boolean): Boolean =
        run(store, frame, null, 1, checkpoints = enabled, calls = false)

    /** Keep the checkpoint-free benchmark control on exactly the same instruction stream. */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun run(
        store: Store,
        frame: GuestCallFrame,
        memory: MemoryInstance?,
        depthLimit: Int,
        checkpoints: Boolean,
        calls: Boolean,
    ): Boolean {
        val data = memory?.buffer
        val limit = memory?.byteSize ?: 0
        val code = code
        val slots = slots
        val callers = callers
        val signals = store.controller.signals
        val interval = store.config.checkpointInterval
        var charged = interval - store.instructionsUntilCheckpoint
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
                    if (a != 0) {
                        val left = slots[base + (a and 255)]
                        val right = if (word and I32Op.IMMEDIATE != 0) b else slots[base + b]
                        slots[base + dest] = executeI32Binary(a ushr 8, left, right)
                    }
                    if (depth + 1 == depthLimit || (checkpoints && signals.pending)) {
                        val costBeforeCall = charged + (word shr I32Op.COST_SHIFT)
                        return publish(store, frame, depth, pc, interval - costBeforeCall)
                    }
                    if (checkpoints) charged = 0
                    callers[depth++] = pc
                    val next = base + stride
                    if (parameters == 1) {
                        slots[next] = slots[base + dest]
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
                        return publish(store, frame, depth, origin, interval - (charged + sites[origin].offset))
                    }
                    for (i in 0 until locals) store.stack.locals.setI32(frame.localsBase + i, slots[i])
                    if (checkpoints) {
                        store.instructionsUntilCheckpoint = interval - (charged + (word shr I32Op.COST_SHIFT))
                    }
                    return true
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
                        store.stack.values.addLastI32(result)
                        if (checkpoints) store.instructionsUntilCheckpoint = interval - charged
                        return true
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
                        val target = if (op == I32Op.TABLE) {
                            val choices = tables[b]
                            val index = slots[base + a]
                            if (index in 0 until choices.lastIndex) choices[index] else choices.last()
                        } else b
                        if (checkpoints) {
                            if (target <= pc) {
                                if (signals.pending) {
                                    return publish(store, frame, depth, pc, interval - (charged + sites[pc].offset))
                                }
                                charged = if (op == I32Op.TABLE) -sites[target].offset else word shr I32Op.COST_SHIFT
                            } else {
                                charged += word shr I32Op.COST_SHIFT
                                if (op == I32Op.TABLE) charged -= sites[target].offset
                            }
                        }
                        pc = target
                        continue
                    }
                }
                I32Op.LOAD, I32Op.STORE -> {
                    val bytes = checkNotNull(data)
                    val address = slots[base + if (op == I32Op.LOAD) a ushr 8 else dest]
                    val opcode = a and 255
                    val width = when (opcode) {
                        0x28, 0x36 -> 4
                        0x2c, 0x2d, 0x3a -> 1
                        else -> 2
                    }
                    if (address < 0 || b > limit - width || address > limit - width - b) {
                        // Run the faulting operation in the normal interpreter for an exact trap.
                        return publish(store, frame, depth, pc, interval - (charged + sites[pc].offset))
                    }
                    if (op == I32Op.LOAD) {
                        slots[base + dest] = load(bytes, opcode, address + b)
                    } else {
                        val value = slots[base + dest + 1]
                        val start = address + b
                        bytes[start] = value.toByte()
                        if (width > 1) bytes[start + 1] = (value ushr 8).toByte()
                        if (width == 4) {
                            bytes[start + 2] = (value ushr 16).toByte()
                            bytes[start + 3] = (value ushr 24).toByte()
                        }
                    }
                }
                else -> {
                    val left = slots[base + (a and 255)]
                    val right = when {
                        word and I32Op.IMMEDIATE == 0 -> slots[base + b]
                        a < 256 -> b
                        else -> {
                            // Only non-recursive arithmetic plans combine two rows.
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
                                    return publish(store, frame, depth, pc, interval - (charged + sites[pc].offset))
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

    private fun load(bytes: ByteArray, opcode: Int, address: Int): Int {
        val low = bytes[address].toInt()
        if (opcode == 0x2c) return low
        if (opcode == 0x2d) return low and 255
        val half = (low and 255) or (bytes[address + 1].toInt() shl 8)
        if (opcode == 0x2e) return half
        if (opcode == 0x2f) return half and 0xffff
        return (half and 0xffff) or ((bytes[address + 2].toInt() and 255) shl 16) or
            (bytes[address + 3].toInt() shl 24)
    }

    /**
     * Rebuild the caller chain only when leaving the plan early. Parked callers
     * have consumed the arguments, but have not yet received the return value.
     * Their next PC is the instruction following the call. The innermost
     * frame is still before the operation that could not execute.
     */
    private fun publish(
        store: Store,
        root: GuestCallFrame,
        depth: Int,
        pc: Int,
        remaining: Int,
    ): Boolean {
        if (store.config.checkpointMode == CheckpointMode.Enabled) store.instructionsUntilCheckpoint = remaining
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
                    root.instance, root.functionIndex, root.functionName, root.type,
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
        return false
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
}

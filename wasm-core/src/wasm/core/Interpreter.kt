package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.Fusion
import io.heapy.kwasm.ir.IrInstruction
import io.heapy.kwasm.ir.lower
import io.heapy.kwasm.ir.operation
import io.heapy.kwasm.ir.requiresCallCheckpoint

/**
 * Suspendable interpreter whose value stack, call frames, and control frames
 * are heap data owned by [Store]. Guest calls never recurse on the host stack.
 */
internal object Interpreter {
    private enum class DispatchExit { Redispatch, Source, HostImport, BeforeInstruction, AfterInstruction }

    /** Suspension stays outside the IR loop, including for dynamically resolved host calls. */
    suspend fun run(store: Store) {
        val customCosts = store.config.fuelEnabled && !store.budgetFuelEnabled
        val checkpoints = store.config.checkpointMode == CheckpointMode.Enabled
        dispatch@ while (store.stack.frames.isNotEmpty()) {
            val frame = store.stack.frames.last()
            val control = frame.controls.lastOrNull()
                ?: throw ExecutionTrap(TrapKind.UNREACHABLE_PARENT, "function has no control frame")
            if (control.pc >= control.body.size) {
                finishControl(store, frame, control)
                continue
            }
            if (!customCosts && control.bodyPlan !== EMPTY_BODY_PLAN) {
                if (control.pc == 0 && control.kind == ControlKind.Function && runI32Entry(store, frame, control)) {
                    continue
                }
                var paid = false
                while (true) {
                    val exit = if (checkpoints) {
                        runChecked(store, frame, control, paid)
                    } else {
                        runUnchecked(store, frame, control)
                    }
                    if (exit == DispatchExit.Redispatch) continue@dispatch
                    if (exit == DispatchExit.HostImport) {
                        store.invokePendingImport()
                        continue@dispatch
                    }
                    if (exit == DispatchExit.Source) break
                    paid = exit == DispatchExit.BeforeInstruction
                    store.checkpoint(handleFuel = false, listenerAlreadyNotified = true, pendingInstruction = paid)
                    // A backedge may have popped the control that issued it.
                    if (!paid) continue@dispatch
                }
            }
            val instruction = control.body[control.pc]
            if (customCosts) {
                store.beforeMeteredInstruction(instruction, instruction.requiresCallCheckpoint())
            } else if (checkpoints && store.beforeUnmeteredInstructionRequiresSlowCheckpoint(
                    forceCheckpoint = instruction.requiresCallCheckpoint(),
                )
            ) {
                store.checkpoint(handleFuel = false, listenerAlreadyNotified = true, pendingInstruction = true)
            }
            control.pc++
            executeInstruction(store, frame, instruction)
            if (store.config.canonicalizeNaNs) store.stack.values.canonicalizeTopNaN()
            store.stack.ensureValueLimit()
        }
    }

    private fun ExecutionStack.left(frame: GuestCallFrame, control: GuestControlFrame): Boolean =
        frames.lastOrNull() !== frame || frame.controls.lastOrNull() !== control

    /** On a side exit the slot program may have reconstructed a nested frame or control. */
    private fun runI32Entry(store: Store, frame: GuestCallFrame, control: GuestControlFrame): Boolean {
        if (store.config.fuelEnabled || store.config.listener != null || store.stack.values.size != control.stackBase) {
            return false
        }
        val program = store.code.i32.plan(frame, control) ?: return false
        if (program.execute(store, frame)) {
            finishControl(store, frame, control)
            return true
        }
        return store.stack.left(frame, control)
    }

    private fun runChecked(
        store: Store,
        frame: GuestCallFrame,
        control: GuestControlFrame,
        paid: Boolean,
    ): DispatchExit = runLinear(store, frame, control, checkpoints = true, firstPaid = paid)

    /** Benchmark the same loop with cooperative polling compiled out. */
    private fun runUnchecked(store: Store, frame: GuestCallFrame, control: GuestControlFrame): DispatchExit =
        runLinear(store, frame, control, checkpoints = false, firstPaid = false)

    /**
     * Both entry points inline this loop with a constant checkpoint policy. Keep PC
     * and countdown in locals between observable instructions.
     * [firstPaid] prevents double charging an instruction that parked at its checkpoint.
     */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun runLinear(
        store: Store,
        frame: GuestCallFrame,
        control: GuestControlFrame,
        checkpoints: Boolean,
        firstPaid: Boolean,
    ): DispatchExit {
        val canonicalizeNaNs = store.config.canonicalizeNaNs
        val maxSlots = store.config.limits.maxValueStackSlots
        val body = control.body
        val ir = control.bodyPlan.ir
        val fusions = control.bodyPlan.fusions
        val stack = store.stack.values
        val locals = store.stack.locals
        val scratch = store.code.expressionScratch
        val base = frame.localsBase
        val instance = frame.instance
        var pc = control.pc
        var remaining = if (checkpoints) store.instructionsUntilCheckpoint else 0
        var paid = firstPaid
        val size = body.size
        while (pc < size) {
            val op = ir.operation(body, pc)
            if (op.needsRuntime) {
                control.pc = pc
                if (checkpoints) store.instructionsUntilCheckpoint = remaining
                return DispatchExit.Source
            }
            val fusion = fusions?.get(pc)?.toInt() ?: 0
            val count = Fusion.length(fusion)
            if (fusion != 0 && (!checkpoints || !paid && remaining > count) &&
                Fusion.stackGrowth(fusion) <= maxSlots - stack.size
            ) {
                val kind = Fusion.kind(fusion)
                val code = checkNotNull(ir)
                if (kind == Fusion.COMPARE_BRANCH) {
                    val outcome = compareBranch(frame, locals, base, code, pc)
                    if (outcome != DEFER_BRANCH) {
                        pc += count
                        if (checkpoints) remaining -= count
                        if (outcome == FALL_THROUGH) continue
                        control.pc = pc
                        if (checkpoints) store.instructionsUntilCheckpoint = remaining
                        check(!branch(store, frame, outcome.toInt()))
                        return DispatchExit.Redispatch
                    }
                } else {
                    control.pc = pc
                    if (checkpoints) store.instructionsUntilCheckpoint = remaining
                    if (executeFusion(instance, control, stack, locals, base, scratch, code, pc, fusion)) {
                        pc += count
                        if (checkpoints) remaining -= count
                        if (kind == Fusion.UPDATE_BRANCH) {
                            control.pc = pc
                            if (checkpoints) store.instructionsUntilCheckpoint = remaining
                            if (branch(store, frame, code[pc - 1].immediate)) return DispatchExit.AfterInstruction
                            if (store.stack.left(frame, control)) return DispatchExit.Redispatch
                            pc = control.pc
                            if (checkpoints) remaining = store.instructionsUntilCheckpoint
                        }
                        continue
                    }
                }
            }

            if (checkpoints) {
                if (paid) {
                    paid = false
                } else {
                    remaining--
                    if (op.callCheckpoint || remaining <= 0) {
                        control.pc = pc
                        store.instructionsUntilCheckpoint = remaining
                        if (store.checkpointRequiresSlowCheckpoint(pendingInstruction = true)) {
                            return DispatchExit.BeforeInstruction
                        }
                        remaining = store.instructionsUntilCheckpoint
                    }
                }
            }

            if (op.changesControl || op.mayTrap) {
                control.pc = pc + 1
                if (checkpoints) store.instructionsUntilCheckpoint = remaining
            }
            if (op.changesControl) {
                if (op.callCheckpoint) {
                    // A tail call can immediately reuse both the frame and the control.
                    return if (instance.prepareCall(op)) DispatchExit.HostImport else DispatchExit.Redispatch
                }
                if (op.opcode in 0x08..0x0A) {
                    // A legacy catch replaces the current body's code without changing its control.
                    return if (dispatchGuestException(store, frame, op)) DispatchExit.AfterInstruction
                    else DispatchExit.Redispatch
                }
                if (executeIrControl(store, frame, op, body, pc)) return DispatchExit.AfterInstruction
                if (store.stack.left(frame, control)) return DispatchExit.Redispatch
                pc = control.pc
                if (checkpoints) remaining = store.instructionsUntilCheckpoint
            } else {
                executeLinearHotInstruction(stack, locals, base, instance, op, body, pc)
                pc++
            }
            if (canonicalizeNaNs) stack.canonicalizeTopNaN()
            if (stack.size > maxSlots) {
                control.pc = pc
                if (checkpoints) store.instructionsUntilCheckpoint = remaining
                store.stack.ensureValueLimit()
            }
        }
        control.pc = pc
        if (checkpoints) store.instructionsUntilCheckpoint = remaining
        finishControl(store, frame, control)
        return DispatchExit.Redispatch
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun executeLinearHotInstruction(
        stack: RuntimeValueStack,
        locals: RuntimeValueStack,
        localsBase: Int,
        instance: Instance,
        op: IrInstruction,
        body: List<Instr>,
        pc: Int,
    ) {
        val immediate = op.immediate
        when (val opcode = op.opcode) {
            0x1A -> stack.dropLast(immediate)
            0x1B, 0x1C -> select(stack)
            0x20 -> locals.copyTo(
                localsBase + immediate,
                stack,
            )
            0x21 -> stack.moveLastTo(
                locals,
                localsBase + immediate,
            )
            0x22 -> stack.copyTo(
                stack.lastIndex,
                locals,
                localsBase + immediate,
            )
            in 0x23..0x26 -> execGlobalOrTable(instance, opcode, immediate, stack)
            in 0x28..0x35 -> execLoad(instance, opcode, op.memoryIndex, op.offset, stack)
            in 0x36..0x3E -> execStore(instance, opcode, op.memoryIndex, op.offset, stack)
            0x3F -> execMemorySize(instance, immediate, stack)
            0x40 -> execMemoryGrow(instance, immediate, stack)
            0x41 -> stack.addLastI32(immediate)
            0x42 -> stack.addLastI64((body[pc] as I64Const).value)
            0x43 -> stack.addLastF32(Float.fromBits(immediate))
            0x44 -> stack.addLastF64((body[pc] as F64Const).value)
            in 0x45..0xC4 -> execNumeric(opcode, stack)
            0xD0 -> stack.addLast(nullValue((body[pc] as RefNull).heap, instance.module))
            0xD1 -> refIsNull(stack)
            0xD2 -> stack.addLast(Value.Ref.Func(immediate, instance))
            0xD3 -> stack.addLastI32(if (stack.removeLastRefsEqual()) 1 else 0)
            0xD4 -> if (stack.lastIsNullRef()) throw ExecutionTrap.nullReference()
            0xFB -> execGc(instance, stack, body[pc] as Gc)
            in 0x08FC..0x11FC -> execBulk(instance, body[pc] as Bulk, stack)
            else -> execTruncSat(opcode, stack)
        }
    }

    /** The caller publishes the next PC before transferring control. Only a loop edge can park. */
    private fun executeIrControl(
        store: Store,
        frame: GuestCallFrame,
        op: IrInstruction,
        body: List<Instr>,
        pc: Int,
    ): Boolean {
        val stack = store.stack.values
        when (op.opcode) {
            in 0x02..0x04, 0x06, 0x1F -> enterBlock(frame, stack, body[pc])
            0x0C -> return branch(store, frame, op.immediate)
            0x0D -> return stack.removeLastI32() != 0 && branch(store, frame, op.immediate)
            0x0E -> return branch(store, frame, (body[pc] as BrTable).depthFor(stack.removeLastI32()))
            0x0F -> finishFunction(store, frame)
            else -> error("invalid control transfer")
        }
        return false
    }

    private fun BrTable.depthFor(selector: Int): Int = rawTargets.getOrElse(selector) { defaultTarget }

    private fun enterBlock(frame: GuestCallFrame, stack: RuntimeValueStack, instruction: Instr) {
        when (instruction) {
            is Block -> pushControl(frame, stack, ControlKind.Block, instruction.blockType, instruction.body)
            is Loop -> pushControl(frame, stack, ControlKind.Loop, instruction.blockType, instruction.body)
            is If -> pushControl(
                frame, stack, ControlKind.If, instruction.blockType,
                if (stack.removeLastI32() != 0) instruction.thenBody else instruction.elseBody,
            )
            is ExceptionBlock -> pushControl(
                frame, stack, if (instruction is TryTable) ControlKind.TryTable else ControlKind.LegacyTry,
                instruction.blockType, instruction.body, instruction,
            )
            else -> error("invalid block")
        }
    }

    private fun refIsNull(stack: RuntimeValueStack) {
        val isNull = stack.lastIsNullRef()
        stack.dropLast(1)
        stack.addLastI32(if (isNull) 1 else 0)
    }

    private suspend fun executeInstruction(
        store: Store,
        frame: GuestCallFrame,
        instruction: Instr,
    ) {
        val instance = frame.instance
        val stack = store.stack.values
        when (instruction) {
            is Block, is Loop, is If, is ExceptionBlock -> enterBlock(frame, stack, instruction)
            Else, End, Nop -> Unit
            Unreachable -> throw ExecutionTrap.unreachable()
            Return -> finishFunction(store, frame)
            is Br -> {
                if (branch(store, frame, instruction.depth)) {
                    store.checkpoint(
                        handleFuel = false,
                        listenerAlreadyNotified = true,
                    )
                }
            }
            is BrIf -> {
                if (
                    stack.removeLastI32() != 0 &&
                    branch(store, frame, instruction.depth)
                ) {
                    store.checkpoint(
                        handleFuel = false,
                        listenerAlreadyNotified = true,
                    )
                }
            }
            is BrTable -> {
                val depth = instruction.depthFor(stack.removeLastI32())
                if (branch(store, frame, depth)) {
                    store.checkpoint(
                        handleFuel = false,
                        listenerAlreadyNotified = true,
                    )
                }
            }
            is CallSite -> {
                val host = when (instruction) {
                    is Call -> instance.prepareCall(instruction.funcIndex, instruction.tail)
                    is CallRef -> instance.prepareReferenceCall(instruction.typeIndex, instruction.tail)
                    is CallIndirect -> instance.prepareTableCall(
                        instruction.typeIndex, instruction.tableIndex, instruction.tail,
                    )
                }
                if (host) store.invokePendingImport()
            }
            is Drop -> stack.dropLast(instruction.n)
            Select -> select(stack)
            is SelectT -> select(stack)
            is I32Const -> stack.addLastI32(instruction.value)
            is I64Const -> stack.addLastI64(instruction.value)
            is F32Const -> stack.addLastF32(instruction.value)
            is F64Const -> stack.addLastF64(instruction.value)
            is RefNull -> stack.addLast(nullValue(instruction.heap, instance.module))
            RefIsNull -> refIsNull(stack)
            is RefFunc -> stack.addLast(Value.Ref.Func(instruction.funcIndex, instance))
            RefEq -> {
                stack.addLastI32(if (stack.removeLastRefsEqual()) 1 else 0)
            }
            RefAsNonNull -> {
                if (stack.lastIsNullRef()) throw ExecutionTrap.nullReference()
            }
            is BrOnNull -> {
                if (stack.lastIsNullRef()) {
                    stack.removeLast()
                    if (branch(store, frame, instruction.depth)) {
                        store.checkpoint(
                            handleFuel = false,
                            listenerAlreadyNotified = true,
                        )
                    }
                }
            }
            is BrOnNonNull -> {
                if (stack.lastIsNullRef()) {
                    stack.removeLast()
                } else {
                    if (branch(store, frame, instruction.depth)) {
                        store.checkpoint(
                            handleFuel = false,
                            listenerAlreadyNotified = true,
                        )
                    }
                }
            }
            is Throw, ThrowRef, is Rethrow -> {
                if (dispatchGuestException(store, frame, lower(instruction))) {
                    store.checkpoint(handleFuel = false, listenerAlreadyNotified = true)
                }
            }
            is Gc -> if (instruction.subOpcode in 24..25) {
                val value = stack.last() as Value.Ref
                val matches = instance.module.referenceMatches(value, instruction.targetType!!)
                if (matches == (instruction.subOpcode == 24) && branch(store, frame, instruction.depth)) {
                    store.checkpoint(handleFuel = false, listenerAlreadyNotified = true)
                }
            } else {
                execGc(instance, stack, instruction)
            }
            is LocalGet -> store.stack.locals.copyTo(frame.localsBase + instruction.index, stack)
            is LocalSet -> stack.moveLastTo(store.stack.locals, frame.localsBase + instruction.index)
            is LocalTee -> stack.copyTo(stack.lastIndex, store.stack.locals, frame.localsBase + instruction.index)
            is GlobalGet, is GlobalSet, is TableGet, is TableSet ->
                execGlobalOrTable(instance, instruction.opcode, instruction.index, stack)
            is Load -> execLoad(instance, instruction.opcode, instruction.memoryIndex, instruction.offset, stack)
            is Instr.Store -> execStore(instance, instruction.opcode, instruction.memoryIndex, instruction.offset, stack)
            is MemorySize -> execMemorySize(instance, instruction.memoryIndex, stack)
            is MemoryGrow -> execMemoryGrow(instance, instruction.memoryIndex, stack)
            is Bulk -> execBulk(instance, instruction, stack)
            is Numeric -> execNumeric(instruction.opcode, stack)
            is RawImmediate -> throw ExecutionTrap(
                TrapKind.UNREACHABLE,
                "unsupported deferred feature opcode 0x${instruction.opcode.toString(16)}",
            )
        }
    }

    private fun pushControl(
        frame: GuestCallFrame,
        stack: RuntimeValueStack,
        kind: ControlKind,
        blockType: BlockType,
        body: List<Instr>,
        exceptionHandler: Instr.ExceptionBlock? = null,
    ) {
        val signature = when (blockType) {
            BlockType.Empty -> null
            is BlockType.Single -> null
            is BlockType.TypeIndex ->
                frame.instance.module.functionTypeByTypeIndex(blockType.index)
        }
        val parameterCount = signature?.params?.size ?: 0
        val resultCount = signature?.results?.size
            ?: if (blockType is BlockType.Single) 1 else 0
        if (stack.size < parameterCount) {
            throw ExecutionTrap(TrapKind.UNREACHABLE_PARENT, "value stack underflow entering $kind")
        }
        frame.controls.addLast(
            frame.instance.store.stack.acquireControl(
                kind = kind,
                body = body,
                pc = 0,
                stackBase = stack.size - parameterCount,
                parameterCount = parameterCount,
                resultCount = resultCount,
                labelArity = if (kind == ControlKind.Loop) parameterCount else resultCount,
                exceptionHandler = exceptionHandler,
            ),
        )
        // Try a self-contained loop once when entering it. A backedge
        // inside a larger unsupported loop should not retry the planner.
        if (kind == ControlKind.Loop && parameterCount == 0 && resultCount == 0 && body.size >= 5) {
            runI32Entry(frame.instance.store, frame, frame.controls.last())
        }
    }

    private fun select(stack: RuntimeValueStack) {
        val condition = stack.removeLastI32()
        stack.selectLast(keepFirst = condition != 0)
    }

    private fun execGlobalOrTable(instance: Instance, opcode: Int, slot: Int, stack: RuntimeValueStack) {
        when (opcode) {
            0x23 -> stack.addLast(instance.globals[slot].value)            // global.get
            0x24 -> instance.globals[slot].set(stack.removeLast(), instance.gcOwner) // global.set
            0x25 -> {                                                           // table.get
                val table = instance.tables[slot]
                val index = popIndex(stack, table.indexType)
                if (index >= table.size.toULong()) {
                    throw ExecutionTrap.oobTable(index.saturatedInt(), table.size)
                }
                stack.addLast(table.get(index.toInt()))
            }
            0x26 -> {                                                           // table.set
                val v = stack.removeLast() as Value.Ref
                val table = instance.tables[slot]
                val index = popIndex(stack, table.indexType)
                if (index >= table.size.toULong()) {
                    throw ExecutionTrap.oobTable(index.saturatedInt(), table.size)
                }
                table.set(index.toInt(), v)
            }
            else -> error("invalid global or table operation")
        }
    }
}

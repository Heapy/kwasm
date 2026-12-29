package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.Fusion
import io.heapy.kwasm.ir.IrInstruction
import io.heapy.kwasm.ir.mayChooseNaN
import io.heapy.kwasm.ir.operation

/**
 * Suspendable interpreter whose value stack, call frames, and control frames
 * are heap data owned by [Store]. Guest calls never recurse on the host stack.
 */
internal object Interpreter {
    private const val MIN_REGISTER_LOOP_SIZE = 5
    private enum class DispatchExit { Redispatch, Source, HostImport, BeforeInstruction, AfterInstruction, Wait }

    /** Suspension stays outside the IR loop, including for dynamically resolved host calls. */
    suspend fun run(store: Store) {
        val customCosts = store.meter.costs != null
        val checkpoints = store.config.checkpointMode == CheckpointMode.Enabled
        val stepped = customCosts || store.config.listener === StepInterpreter
        val sampler = store.sampler
        dispatch@ while (store.stack.frames.isNotEmpty()) {
            if (sampler != null && sampler.requested) sampler.sample(store.stack)
            var frame = store.stack.frames.last()
            var control = frame.controls.lastOrNull()
                ?: throw ExecutionTrap(TrapKind.UNREACHABLE_PARENT, "function has no control frame")
            if (control.pc >= control.body.size) {
                finishControl(store, frame, control)
                continue
            }
            if (!stepped) {
                val compiled = if (store.config.listener == null) store.compiled else null
                when (compiled?.execute(frame, control)) {
                    CompiledOutcome.Completed -> continue
                    // Always execute the unpaid site before considering another entry, even at PC zero.
                    CompiledOutcome.Resume -> {
                        frame = store.stack.frames.last()
                        control = frame.controls.last()
                    }
                    else -> if (control.pc == 0) {
                        if (control.kind == ControlKind.Function && runRegisterEntry(store, frame, control)) continue
                        // A suspended backedge has already selected its inputs and paid for its poll.
                        if (control.retryRegisters && resumeLoop(store, frame, control)) continue
                    }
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
                    if (store.meter.exhaustedTurn) return
                    store.awaitCheckpoint(beforeInstruction = paid)
                    // A backedge may have popped the control that issued it.
                    if (!paid) {
                        afterPoll(store)
                        continue@dispatch
                    }
                }
            }
            val pc = control.pc
            val instruction = control.body[pc]
            val op = control.bodyPlan.ir.operation(control.body, pc)
            if (customCosts) {
                if (store.meter.exhaustedTurn) return
                store.beforeMeteredInstruction(instruction, op.callCheckpoint)
            } else if (checkpoints) {
                store.meter.remaining--
                if ((store.meter.remaining <= 0 || op.callCheckpoint) &&
                    store.pollCheckpoint(beforeInstruction = true)
                ) {
                    if (store.meter.exhaustedTurn) return
                    store.awaitCheckpoint(beforeInstruction = true)
                }
            }
            if (stepped) store.controller.signals.counters?.regions?.paid(frame, control, pc)
            control.pc = pc + 1
            when (executeStep(store, frame, control, pc, op, instruction)) {
                DispatchExit.HostImport -> store.invokePendingImport()
                DispatchExit.Wait -> {
                    if (store.threadGroup != null) return
                    store.awaitSolitaryWait()
                }
                DispatchExit.AfterInstruction -> {
                    if (!customCosts && store.meter.exhaustedTurn) return
                    store.awaitCheckpoint(beforeInstruction = false)
                    afterPoll(store)
                }
                DispatchExit.Redispatch, null -> Unit
                else -> error("a charged instruction cannot exit before execution")
            }
            store.stack.ensureValueLimit()
        }
    }

    private fun afterPoll(store: Store) {
        val compiled = store.compiled ?: return
        val resumed = store.stack.frames.last()
        compiled.afterPoll(resumed, resumed.controls.last())
    }

    private fun ExecutionStack.left(frame: GuestCallFrame, control: GuestControlFrame): Boolean =
        frames.lastOrNull() !== frame || frame.controls.lastOrNull() !== control

    /** On a side exit the slot program may have reconstructed a nested frame or control. */
    private fun runRegisterEntry(
        store: Store,
        frame: GuestCallFrame,
        control: GuestControlFrame,
        loopType: BlockType = BlockType.Empty,
    ): Boolean {
        if (store.meter.costs != null || store.config.listener != null ||
            store.stack.values.size != control.stackBase + control.parameterCount
        ) {
            store.controller.signals.counters?.reject(Rejection.Observed)
            store.controller.signals.counters?.regions?.unavailable(frame, compiled = false, noPlan = false)
            return false
        }
        // Keep the body visible to compiled loop entries even when the containing function was refused.
        if (store.compiled?.reserves(frame, control) == true) return false
        // Avoid compiling during a short fuel slice. An existing guarded prefix may
        // cost less than the whole body, so let execute check its exact bound.
        if (store.config.fuelEnabled && store.meter.remaining <= control.body.size &&
            !control.bodyPlan.checkedRegisters
        ) {
            store.controller.signals.counters?.rejectShortSlice(store, control.body.size)
            store.controller.signals.counters?.regions?.unavailable(frame, compiled = false, noPlan = false)
            return false
        }
        val trace = store.controller.signals.counters?.regions
        val program = store.code.registers.plan(frame, control, loopType)
        if (program == null) {
            trace?.unavailable(frame, compiled = false, noPlan = true)
            return false
        }
        if (trace?.execute(program, store, frame) ?: program.execute(store, frame)) {
            finishControl(store, frame, control)
            return true
        }
        return store.stack.left(frame, control)
    }

    /** Rejoin only after the branch has selected its label arguments and completed its poll. */
    private fun resumeLoop(store: Store, frame: GuestCallFrame, target: GuestControlFrame): Boolean {
        target.retryRegisters = false
        if (target.body.size < MIN_REGISTER_LOOP_SIZE) return false
        val parent = frame.controls[frame.controls.lastIndex - 1]
        val loop = parent.body[parent.pc - 1] as Loop
        check(loop.body === target.body)
        return runRegisterEntry(store, frame, target, loop.blockType)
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
        var remaining = if (checkpoints) store.meter.remaining else 0
        var paid = firstPaid
        val size = body.size
        while (pc < size) {
            val op = ir.operation(body, pc)
            if (op.needsRuntime) {
                control.pc = pc
                if (checkpoints) store.meter.remaining = remaining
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
                        if (checkpoints) store.meter.remaining = remaining
                        check(!branch(store, frame, outcome.toInt()))
                        return DispatchExit.Redispatch
                    }
                } else {
                    control.pc = pc
                    if (checkpoints) store.meter.remaining = remaining
                    if (executeFusion(instance, control, stack, locals, base, scratch, code, pc, fusion)) {
                        pc += count
                        if (checkpoints) remaining -= count
                        if (kind == Fusion.UPDATE_BRANCH) {
                            control.pc = pc
                            if (checkpoints) store.meter.remaining = remaining
                            if (branch(store, frame, code[pc - 1].immediate)) return DispatchExit.AfterInstruction
                            if (store.stack.left(frame, control) ||
                                control.pc == 0 && (control.retryRegisters || store.compiled != null)
                            ) return DispatchExit.Redispatch
                            pc = control.pc
                            if (checkpoints) remaining = store.meter.remaining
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
                        store.meter.remaining = remaining
                        if (store.pollCheckpoint(beforeInstruction = true)) {
                            return DispatchExit.BeforeInstruction
                        }
                        remaining = store.meter.remaining
                    }
                }
            }

            if (op.changesControl || op.mayTrap) {
                control.pc = pc + 1
                if (checkpoints) store.meter.remaining = remaining
            }
            if (op.changesControl) {
                transfer(store, frame, control, op, pc)?.let { return it }
                pc = control.pc
                if (checkpoints) remaining = store.meter.remaining
            } else {
                executeLinear(stack, locals, base, instance, op, body, pc)
                pc++
            }
            if (stack.size > maxSlots) {
                control.pc = pc
                if (checkpoints) store.meter.remaining = remaining
                store.stack.ensureValueLimit()
            }
        }
        control.pc = pc
        if (checkpoints) store.meter.remaining = remaining
        finishControl(store, frame, control)
        return DispatchExit.Redispatch
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun executeLinear(
        stack: RuntimeValueStack,
        locals: RuntimeValueStack,
        localsBase: Int,
        instance: Instance,
        op: IrInstruction,
        body: List<Instr>,
        pc: Int,
    ) {
        val immediate = op.immediate
        when (val opcode = op.primaryOpcode) {
            0x00 -> throw ExecutionTrap.unreachable()
            0x01 -> Unit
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
            in 0x45..0xC4 -> {
                execNumeric(opcode, stack)
                if (mayChooseNaN(opcode) && instance.store.config.canonicalizeNaNs) stack.canonicalizeTopNaN()
            }
            0xD0 -> stack.addLast(nullValue((body[pc] as RefNull).heap, instance.module))
            0xD1 -> refIsNull(stack)
            0xD2 -> stack.addLast(Value.Ref.Func(immediate, instance))
            0xD3 -> stack.addLastI32(if (stack.removeLastRefsEqual()) 1 else 0)
            0xD4 -> if (stack.lastIsNullRef()) throw ExecutionTrap.nullReference()
            0xFB -> execGc(instance, stack, op, body, pc)
            0xFC -> when (op.subOpcode) {
                in 0..7, in 0x80..0xbb -> execWideNumeric(op.opcode, stack)
                in 8..17 -> execBulk(instance, body[pc] as Bulk, stack)
                else -> execWideArithmetic(op.subOpcode, stack)
            }
            0xFD -> execSimd(instance, body[pc] as Simd, stack, instance.store.config.canonicalizeNaNs)
            else -> error("invalid linear operation")
        }
    }

    /** Null continues in the same body. Any transfer may immediately recycle its frame. */
    @Suppress("NOTHING_TO_INLINE")
    private inline fun transfer(
        store: Store,
        frame: GuestCallFrame,
        control: GuestControlFrame,
        op: IrInstruction,
        pc: Int,
    ): DispatchExit? {
        if (op.callCheckpoint) {
            // A tail call can immediately reuse both the frame and the control.
            return if (frame.instance.prepareCall(op)) DispatchExit.HostImport else DispatchExit.Redispatch
        }
        if (op.opcode in 0x08..0x0A) {
            // A legacy catch replaces the current body's code without changing its control.
            return if (dispatchGuestException(store, frame, op)) DispatchExit.AfterInstruction
            else DispatchExit.Redispatch
        }
        if (executeIrControl(store, frame, op, control.body, pc)) return DispatchExit.AfterInstruction
        return if (store.stack.left(frame, control) || control.pc == 0 && (control.retryRegisters || store.compiled != null)) {
            DispatchExit.Redispatch
        } else null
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
            0x0F -> return branch(store, frame, frame.controls.lastIndex)
            0xD5, 0xD6 -> return stack.branchOnNull(op.opcode == 0xD5) && branch(store, frame, op.immediate)
            0x25_FB, 0x26_FB -> {
                val cast = body[pc] as BrOnCast
                val matches = stack.castDescriptor(cast.targetType.nullable)
                return matches != cast.onFailure && branch(store, frame, op.immediate)
            }
            0x18_FB, 0x19_FB -> {
                val cast = body[pc] as BrOnCast
                val matches = stack.lastMatchesReference(frame.instance.module, cast.targetType)
                return matches != cast.onFailure && branch(store, frame, op.immediate)
            }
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

    /** Custom costs step the same IR one instruction at a time. Wide operands use frozen source. */
    private fun executeStep(
        store: Store,
        frame: GuestCallFrame,
        control: GuestControlFrame,
        pc: Int,
        op: IrInstruction,
        instruction: Instr,
    ): DispatchExit? {
        val instance = frame.instance
        val stack = store.stack.values
        if (!op.needsRuntime) {
            if (op.changesControl) return transfer(store, frame, control, op, pc)
            executeLinear(stack, store.stack.locals, frame.localsBase, instance, op, control.body, pc)
            return null
        }
        when (instruction) {
            is ArrayAccess -> executeArrayAccess(instruction, stack)
            is Load -> execLoad(instance, instruction.opcode, instruction.memoryIndex, instruction.offset, stack)
            is Instr.Store -> execStore(instance, instruction.opcode, instruction.memoryIndex, instruction.offset, stack)
            is CallIndirect -> {
                val host = instance.prepareTableCall(instruction.typeIndex, instruction.tableIndex, instruction.tail)
                return if (host) DispatchExit.HostImport else DispatchExit.Redispatch
            }
            is StackSwitching -> return when (executeStackSwitch(store, frame, instruction)) {
                SwitchResult.Continue -> DispatchExit.Redispatch
                SwitchResult.Host -> DispatchExit.HostImport
                SwitchResult.Checkpoint -> DispatchExit.AfterInstruction
            }
            Else, End -> Unit
            is Atomic -> {
                val wait = executeAtomic(instance, instruction)
                if (wait != null) {
                    store.atomicWait = wait
                    return DispatchExit.Wait
                }
            }
            else -> error("missing executable instruction $instruction")
        }
        return null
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
        // Consider an isolated loop on entry and once more after a suspension.
        if (kind == ControlKind.Loop) {
            if (body.size >= MIN_REGISTER_LOOP_SIZE) {
                runRegisterEntry(frame.instance.store, frame, frame.controls.last(), blockType)
            } else {
                frame.instance.store.controller.signals.counters?.regions?.unavailable(frame, compiled = false, noPlan = true)
            }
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

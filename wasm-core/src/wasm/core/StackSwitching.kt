package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.valueTypeSubtypeAcross

internal enum class SwitchResult { Continue, Host, Checkpoint }

private fun afterTransfer(poll: Boolean): SwitchResult =
    if (poll) SwitchResult.Checkpoint else SwitchResult.Continue

/** A prompt is exactly an inactive caller waiting for the result of a resume. */
internal fun executeStackSwitch(store: Store, frame: GuestCallFrame, op: Instr.StackSwitching): SwitchResult {
    val instance = frame.instance
    val stack = store.stack
    val values = stack.values
    when (op) {
        is Instr.ContNew -> {
            val entry = values.last() as Value.Ref.Func
            if (entry.isNullRef()) throw ExecutionTrap.nullFunctionReference()
            if (entry.owner != null && entry.owner.store !== store) throw ExecutionTrap.castFailure()
            store.gcHeap.reserve(GcHeapCost.continuation(1, 0, 0))
            values.removeLast()
            val function = if (entry.owner == null) entry.copy(owner = instance) else entry
            values.addLast(Value.Ref.Cont(GuestContinuation(instance, op.typeIndex, ContinuationBody(function))))
        }
        is Instr.ContBind -> {
            val ref = store.continuation()
            val count = instance.module.continuationType(op.from).params.size -
                instance.module.continuationType(op.to).params.size
            // The old handle loses its contents. Only the new handle and extra arguments are new.
            store.gcHeap.reserve(GcHeapCost.continuation(count.toLong(), 0, 0))
            values.removeLast()
            val body = ref.consume()
            body.bound = body.bound + values.takeTop(count)
            values.addLast(Value.Ref.Cont(GuestContinuation(instance, op.to, body)))
        }
        is Instr.Resume -> {
            val thrown = if (op.throwRef) {
                (values[values.lastIndex - 1] as Value.Ref.Exn).value ?: throw ExecutionTrap(TrapKind.NULL_EXCEPTION)
            } else null
            val ref = store.continuation()
            val tag = op.throwTag?.let { instance.tags[it] }
            if (tag != null) store.gcHeap.reserve(GcHeapCost.exception(tag.type.params.size))
            values.removeLast()
            val body = ref.consume()
            val exception = when {
                tag != null -> GuestException(tag, values.takeTop(tag.type.params.size), op.throwTag)
                thrown != null -> { values.removeLast(); thrown }
                else -> null
            }
            val arguments = if (exception == null) {
                values.takeTop(instance.module.continuationType(op.typeIndex).params.size)
            } else emptyList()
            return store.enterContinuation(body, arguments, exception)
        }
        is Instr.Suspend -> {
            val tag = instance.tags[op.tagIndex]
            val count = tag.type.params.size
            val prompt = stack.prompt(tag, switch = false, count)
            val handler = stack.frames[prompt.index]
            val depth = checkNotNull(prompt.depth)
            val target = handler.controls.lastIndex - depth
            val type = handler.labelContinuationType(target)
            store.reserveSegment(prompt.index, count)
            val arguments = values.takeTop(count)
            val body = stack.detach(prompt.index)
            val control = handler.controls[target]
            values.truncate(control.stackBase)
            stack.ensureResultCapacity(control.labelArity)
            arguments.forEach(values::addLast)
            values.addLast(Value.Ref.Cont(GuestContinuation(handler.instance, type, body)))
            return afterTransfer(branch(store, handler, depth))
        }
        is Instr.Switch -> {
            val ref = store.continuation()
            val tag = instance.tags[op.tagIndex]
            val callee = instance.module.continuationType(op.typeIndex)
            val count = callee.params.size - 1
            val prompt = stack.prompt(tag, switch = true, count)
            val handler = stack.frames[prompt.index].instance
            val expected = handler.module.continuationType(prompt.typeIndex).results
            // A switch changes the function that returns through the existing prompt.
            if (callee.results.size != expected.size || expected.indices.any {
                    !valueTypeSubtypeAcross(instance.module, callee.results[it], handler.module, expected[it])
                }
            ) throw ExecutionTrap.castFailure()
            store.reserveSegment(prompt.index, count + 1)
            values.removeLast()
            val arguments = values.takeTop(count)
            val back = GuestContinuation(instance, callee.params.last().continuationIndex(), stack.detach(prompt.index))
            return store.enterContinuation(ref.consume(), arguments + Value.Ref.Cont(back), null)
        }
    }
    return SwitchResult.Continue
}

private fun Store.continuation(): GuestContinuation {
    val ref = (stack.values.last() as Value.Ref.Cont).value ?: throw ExecutionTrap(TrapKind.NULL_CONTINUATION)
    if (ref.owner?.store !== this) throw ExecutionTrap.castFailure()
    if (ref.consumed) throw ExecutionTrap(TrapKind.CONTINUATION_CONSUMED)
    return ref
}

private class Prompt(val index: Int, val typeIndex: Int, val depth: Int?)

private fun ExecutionStack.prompt(tag: TagInstance, switch: Boolean, count: Int): Prompt {
    for (index in frames.lastIndex - 1 downTo 0) {
        val frame = frames[index]
        val control = frame.controls.last()
        val resume = control.body.getOrNull(control.pc - 1) as? Instr.Resume ?: continue
        for (handler in resume.handlers) {
            if ((handler.depth == null) == switch && frame.instance.tags[handler.tagIndex] === tag) {
                return Prompt(index, resume.typeIndex, handler.depth)
            }
        }
    }
    val start = values.size - count - if (switch) 1 else 0
    throw UnhandledWasmSuspension(tag, values.toList(start, count), trace())
}

internal fun ValType.continuationIndex(): Int = ((this as RefType).heap as HeapType.Index).value

private fun GuestCallFrame.labelContinuationType(target: Int): Int {
    if (target == 0) return type.results.last().continuationIndex()
    val parent = controls[target - 1]
    val instruction = parent.body[parent.pc - 1]
    val block = when (instruction) {
        is Instr.Block -> instruction.blockType
        is Instr.If -> instruction.blockType
        is Instr.Loop -> instruction.blockType
        is Instr.ExceptionBlock -> instruction.blockType
        else -> error("invalid continuation label")
    }
    return when (block) {
        is BlockType.Single -> block.type
        is BlockType.TypeIndex -> {
            val signature = instance.module.functionTypeByTypeIndex(block.index)
            if (instruction is Instr.Loop) signature.params.last() else signature.results.last()
        }
        BlockType.Empty -> error("missing continuation label type")
    }.continuationIndex()
}

private fun Store.reserveSegment(prompt: Int, operands: Int) {
    val first = stack.frames[prompt + 1]
    val slots = stack.values.size.toLong() - operands - first.stackBase + stack.locals.size - first.localsBase
    var controls = 0L
    for (i in prompt + 1 until stack.frames.size) controls += stack.frames[i].controls.size
    gcHeap.reserve(GcHeapCost.continuation(slots, stack.frames.lastIndex - prompt, controls))
}

private fun GuestCallFrame.rebase(locals: Int, values: Int) {
    localsBase += locals
    stackBase += values
    for (i in 0 until controls.size) controls[i].stackBase += values
}

private fun ExecutionStack.detach(prompt: Int): ContinuationBody {
    val first = frames[prompt + 1]
    val base = first.stackBase
    val localBase = first.localsBase
    val segment = List(frames.lastIndex - prompt) { frames[prompt + 1 + it] }
    for (i in segment.indices.reversed()) frames.removeLast().rebase(-localBase, -base)
    return ContinuationBody(
        frames = segment,
        locals = locals.takeTop(locals.size - localBase),
        values = values.takeTop(values.size - base),
    )
}

private fun Store.enterContinuation(
    body: ContinuationBody,
    arguments: List<Value>,
    exception: GuestException?,
): SwitchResult {
    val entry = body.entry
    if (entry != null) {
        if (exception != null) return afterTransfer(dispatchGuestException(this, exception))
        val parameters = if (body.bound.isEmpty()) arguments else body.bound + arguments
        val host = checkNotNull(entry.owner).prepareCall(entry.index, tail = false, arguments = parameters)
        return if (host) SwitchResult.Host else SwitchResult.Continue
    }
    val limits = config.limits
    if (body.frames.size > limits.maxFrames - stack.frames.size ||
        body.locals.size > limits.maxLocalStackSlots - stack.locals.size
    ) throw ExecutionTrap(TrapKind.CALL_STACK_EXHAUSTED)
    val base = stack.values.size
    val localBase = stack.locals.size
    stack.ensureResultCapacity(body.values.size)
    body.values.forEach(stack.values::addLast)
    body.locals.forEach(stack.locals::addLast)
    for (frame in body.frames) {
        frame.rebase(localBase, base)
        for (depth in 0 until frame.controls.size) {
            val control = frame.controls[depth]
            if (control.bodyPlan === EMPTY_BODY_PLAN) {
                control.bodyPlan = code.planFor(control.body, if (depth == 0) frame.instance.module else null, frame.functionIndex)
            }
        }
        stack.frames.addLast(frame)
    }
    if (exception != null) return afterTransfer(dispatchGuestException(this, exception))
    stack.ensureResultCapacity(body.bound.size + arguments.size)
    body.bound.forEach(stack.values::addLast)
    arguments.forEach(stack.values::addLast)
    return SwitchResult.Continue
}

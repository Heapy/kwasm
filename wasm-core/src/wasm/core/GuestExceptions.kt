package io.heapy.kwasm

import io.heapy.kwasm.binary.CatchClause
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.ir.IrInstruction

/** Guest handlers are explicit control transfers. Only a catch to a loop can request a checkpoint. */
internal fun dispatchGuestException(store: Store, origin: GuestCallFrame, op: IrInstruction): Boolean {
    val stack = store.stack
    val exception = when (op.opcode) {
        0x08 -> {
            val tag = origin.instance.tags[op.immediate]
            val count = tag.type.params.size
            store.gcHeap.reserve(GcHeapCost.exception(count))
            GuestException(tag, stack.values.takeTop(count), op.immediate)
        }
        0x09 -> {
            val index = origin.controls.lastIndex - op.immediate
            val caught = if (index in 0 until origin.controls.size) origin.controls[index].caughtException else null
            caught ?: throw ExecutionTrap(TrapKind.UNREACHABLE_PARENT, "invalid rethrow depth ${op.immediate}")
        }
        0x0A -> {
            val ref = stack.values.removeLast() as? Value.Ref.Exn ?: throw ExecutionTrap.castFailure()
            ref.value ?: throw ExecutionTrap.nullReference()
        }
        else -> error("invalid throw opcode")
    }

    return dispatchGuestException(store, exception)
}

internal fun dispatchGuestException(store: Store, exception: GuestException): Boolean {
    val stack = store.stack
    for (frameIndex in stack.frames.lastIndex downTo 0) {
        val frame = stack.frames[frameIndex]
        var index = frame.controls.lastIndex
        while (index >= 0) {
            val control = frame.controls[index]
            when (val handler = control.exceptionHandler) {
                is Instr.TryTable -> {
                    val clause = handler.catches.firstOrNull {
                        it is CatchClause.All || it is CatchClause.Tagged && frame.instance.tags[it.tagIndex] === exception.tag
                    }
                    if (clause != null) {
                        stack.unwindTo(frameIndex, index)
                        // The encoded depth starts outside the try_table. Place the validated
                        // payload directly at the destination, discarding intervening operands.
                        val depth = clause.depth + 1
                        val target = frame.controls[index - depth]
                        stack.values.truncate(target.stackBase)
                        stack.ensureResultCapacity(target.labelArity)
                        if (clause is CatchClause.Tagged) exception.arguments.forEach(stack.values::addLast)
                        if (clause.withReference) stack.values.addLast(Value.Ref.Exn(exception))
                        return branch(store, frame, depth)
                    }
                }
                is Instr.LegacyTry -> {
                    val match = handler.catches.firstOrNull { frame.instance.tags[it.tagIndex] === exception.tag }
                    val body = match?.body ?: handler.catchAll
                    if (body != null) {
                        stack.unwindTo(frameIndex, index)
                        stack.values.truncate(control.stackBase)
                        if (match != null) {
                            stack.ensureResultCapacity(exception.size)
                            exception.arguments.forEach(stack.values::addLast)
                        }
                        control.body = body
                        control.bodyPlan = store.code.planFor(body)
                        control.pc = 0
                        control.exceptionHandler = null
                        control.caughtException = exception
                        return false
                    }
                    index -= handler.delegateDepth ?: 0
                }
                null -> Unit
            }
            index--
        }
    }
    throw UncaughtWasmException(exception)
}

private fun ExecutionStack.unwindTo(frameIndex: Int, controlIndex: Int) {
    while (frames.lastIndex > frameIndex) releaseLastFrame()
    val frame = frames.last()
    while (frame.controls.lastIndex > controlIndex) releaseLastControl(frame)
}

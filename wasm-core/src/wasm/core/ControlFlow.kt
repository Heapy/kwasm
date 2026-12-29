package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind

internal fun branch(store: Store, frame: GuestCallFrame, depth: Int): Boolean {
    if (depth < 0 || depth >= frame.controls.size) {
        throw ExecutionTrap(TrapKind.UNREACHABLE_PARENT, "invalid branch depth $depth")
    }
    val targetIndex = frame.controls.lastIndex - depth
    val target = frame.controls[targetIndex]
    store.controller.signals.counters?.regions?.branch(frame, targetIndex)
    while (frame.controls.lastIndex > targetIndex) {
        store.stack.releaseLastControl(frame)
    }
    if (target.kind != ControlKind.Loop) {
        finishControl(store, frame, target)
        return false
    }
    // A loop branch supplies the next iteration's parameters. All other labels take results.
    store.stack.values.retainTopAt(target.stackBase, target.labelArity)
    target.pc = 0
    val counters = store.controller.signals.counters
    if (counters != null) counters.owner(frame).backedges++
    if (store.config.checkpointMode == CheckpointMode.Enabled &&
        store.pollCheckpoint(beforeInstruction = false)
    ) return true
    store.compiled?.afterPoll(frame, target)
    // Retry from the dispatcher. A plan can rebuild an inner control by reusing the
    // object just popped above. The linear interpreter still holds its old body.
    return false
}

internal fun finishControl(store: Store, frame: GuestCallFrame, control: GuestControlFrame) {
    store.controller.signals.counters?.regions?.finish(frame, control)
    store.stack.values.retainTopAt(control.stackBase, control.resultCount)
    if (control.kind != ControlKind.Function) {
        store.stack.releaseLastControl(frame)
        return
    }
    store.stack.popFrame()
    store.config.listener?.let { listener ->
        listener.onCallFinished(
            frame.instance,
            frame.functionIndex,
            store.stack.values.toList(frame.stackBase, frame.type.results.size),
        )
    }
    store.stack.recycleFrame(frame)
}

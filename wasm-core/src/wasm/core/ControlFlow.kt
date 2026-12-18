package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind

internal fun branch(store: Store, frame: GuestCallFrame, depth: Int): Boolean {
    if (depth < 0 || depth >= frame.controls.size) {
        throw ExecutionTrap(TrapKind.UNREACHABLE_PARENT, "invalid branch depth $depth")
    }
    val targetIndex = frame.controls.lastIndex - depth
    val target = frame.controls[targetIndex]
    while (frame.controls.lastIndex > targetIndex) {
        store.stack.releaseLastControl(frame)
    }
    store.stack.values.retainTopAt(target.stackBase, target.labelArity)

    when (target.kind) {
        ControlKind.Loop -> {
            target.pc = 0
            if (store.config.checkpointMode == CheckpointMode.Enabled) {
                return store.pollCheckpoint(beforeInstruction = false)
            }
        }
        ControlKind.Function -> finishFunction(store, frame)
        ControlKind.Block,
        ControlKind.If,
        ControlKind.TryTable,
        ControlKind.LegacyTry,
        -> store.stack.releaseLastControl(frame)
    }
    return false
}

internal fun finishControl(store: Store, frame: GuestCallFrame, control: GuestControlFrame) {
    if (control.kind == ControlKind.Function) {
        finishFunction(store, frame)
    } else {
        store.stack.values.retainTopAt(control.stackBase, control.resultCount)
        store.stack.releaseLastControl(frame)
    }
}

internal fun finishFunction(
    store: Store,
    frame: GuestCallFrame,
) {
    val resultCount = frame.type.results.size
    store.stack.values.retainTopAt(frame.stackBase, resultCount)
    val removed = store.stack.frames.lastOrNull() === frame
    if (removed) {
        store.stack.popFrame()
    }
    store.config.listener?.let { listener ->
        listener.onCallFinished(
            frame.instance,
            frame.functionIndex,
            store.stack.values.toList(frame.stackBase, resultCount),
        )
    }
    if (removed) store.stack.recycleFrame(frame)
}

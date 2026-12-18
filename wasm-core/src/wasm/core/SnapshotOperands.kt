package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.InstructionState
import io.heapy.kwasm.binary.isValueSubtype
import io.heapy.kwasm.ir.sourcePosition
import io.heapy.kwasm.ir.visitStackMaps

/**
 * Controls identify the exact lexical location of each saved function.
 * Check the live operands and locals there before committing any host state.
 */
internal fun Instance.validateSnapshotOperands(
    snapshot: RuntimeStoreSnapshot,
    values: List<Value>,
    controls: List<RuntimeObjectStack<GuestControlFrame>>,
) {
    val frames = snapshot.frames
    if (frames.isEmpty()) {
        if (values.isNotEmpty()) throw SnapshotStateException("value stack has no owning function")
        return
    }
    if (frames.first().stackBase != 0) throw SnapshotStateException("first frame has a nonzero stack base")
    val points = frames.mapIndexed { index, frame ->
        val control = controls[index].last()
        sourcePosition(frame.functionIndex, control.body, control.pc)
    }
    module.visitStackMaps(points) { index, state ->
        val frame = frames[index]
        val control = controls[index].last()
        validateFrameState(index, frame, controls[index], state)
        val child = frames.getOrNull(index + 1)
        val pending = if (child == null) snapshot.pendingImport else null
        val callee = child?.functionIndex ?: pending?.functionIndex
        val waiting = if (callee == null) 0 else {
            checkReturnTypes(index, control, callee, pending != null)
        }
        // A call has consumed its arguments. The validator has already
        // pushed its result types, but the live callee has not returned.
        val count = state.operands.size - waiting
        val end = child?.stackBase ?: values.size
        if (count < 0 || count != end - frame.stackBase) {
            throw SnapshotStateException("frame $index has an inconsistent operand stack height")
        }
        for (slot in 0 until count) {
            val expected = state.operands[slot]
            if (expected == null || !values[frame.stackBase + slot].matches(expected, module)) {
                throw SnapshotStateException("frame $index operand $slot does not match $expected")
            }
        }
    }
}

private fun Instance.validateFrameState(
    index: Int,
    frame: RuntimeFrameSnapshot,
    controls: RuntimeObjectStack<GuestControlFrame>,
    state: InstructionState,
) {
    if (!state.reachable) throw SnapshotStateException("frame $index cannot resume at an unreachable instruction")
    if (state.controls.size != controls.size) {
        throw SnapshotStateException("frame $index has the wrong control depth")
    }
    state.controls.forEachIndexed { depth, site ->
        val control = controls[depth]
        if (control.stackBase - frame.stackBase != site.height) {
            throw SnapshotStateException("frame $index control $depth has an inconsistent stack base")
        }
        if (control.parameterCount != site.parameterCount || control.resultCount != site.resultCount ||
            control.labelArity != site.labelTypes.size
        ) {
            throw SnapshotStateException("frame $index control $depth has arities inconsistent with its block signature")
        }
    }
    val locals = frame.locals(this)
    if (locals.size != state.locals.size) {
        throw SnapshotStateException("frame $index has ${locals.size} locals; expected ${state.locals.size}")
    }
    locals.forEachIndexed { slot, value ->
        val type = state.locals[slot]
        // Non-defaultable locals start with a null placeholder. It is
        // legal only before the validator requires the slot to be assigned.
        val unset = !state.isInitialized(slot) && value == zeroOf(type, module)
        if (!unset && !value.matches(type, module)) {
            throw SnapshotStateException("frame $index local $slot has ${value.valueType()}, expected $type")
        }
        validateSnapshotValue(value) { "frame $index local $slot" }
    }
}

private fun Instance.checkReturnTypes(
    index: Int,
    control: GuestControlFrame,
    callee: Int,
    pendingHost: Boolean,
): Int {
    val expected = when (val call = control.body.getOrNull(control.pc - 1)) {
        is Instr.Call -> {
            if (isImportedFunction(call.funcIndex) && guestTarget(call.funcIndex) == null &&
                (!pendingHost || callee != call.funcIndex)
            ) {
                throw SnapshotStateException("frame $index is waiting for a different host function")
            }
            functionType(call.funcIndex)
        }
        is Instr.CallIndirect -> module.functionTypeByTypeIndex(call.typeIndex)
        is Instr.CallRef -> module.functionTypeByTypeIndex(call.typeIndex)
        else -> throw SnapshotStateException("frame $index is waiting for a call at a non-call instruction")
    }.results
    // A tail call can replace the original callee with a different signature.
    val actual = functionType(callee).results
    if (actual.size != expected.size || actual.indices.any { !module.isValueSubtype(actual[it], expected[it]) }) {
        throw SnapshotStateException("frame $index is waiting for incompatible call results")
    }
    return expected.size
}

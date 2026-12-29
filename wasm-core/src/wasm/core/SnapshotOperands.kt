package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.InstructionState
import io.heapy.kwasm.binary.valueTypeSubtypeAcross
import io.heapy.kwasm.ir.sourcePosition
import io.heapy.kwasm.ir.visitStackMaps

/**
 * Controls identify the exact lexical location of each saved function.
 * Check the live operands and locals there before committing any host state.
 */
internal fun Instance.validateSnapshotOperands(
    frames: List<BoundFrame>,
    values: List<Value>,
    pendingImport: RuntimePendingImportSnapshot?,
    suspendedResults: Int = 0,
    continuedBy: GuestCallFrame? = null,
) {
    if (frames.isEmpty()) {
        if (values.isNotEmpty()) throw SnapshotStateException("value stack has no owning function")
        return
    }
    if (frames.first().guest.stackBase != 0) throw SnapshotStateException("first frame has a nonzero stack base")
    var local = true
    val points = frames.map { bound ->
        val frame = bound.guest
        if (frame.instance !== this) local = false
        val control = frame.controls.last()
        sourcePosition(frame.functionIndex, control.body, control.pc)
    }
    fun validate(index: Int, state: InstructionState) {
        val frame = frames[index].guest
        val control = frame.controls.last()
        val member = frame.instance
        member.validateFrameState(index, frame, frames[index].locals, state)
        val child = frames.getOrNull(index + 1)?.guest
        val next = child ?: continuedBy
        val pending = if (next == null) pendingImport else null
        val callee = next?.functionIndex ?: pending?.functionIndex
        val waiting = if (callee == null) suspendedResults else {
            member.checkReturnTypes(index, control, callee, pending != null, next?.instance ?: member)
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
            if (expected == null || !values[frame.stackBase + slot].matches(expected, member.module)) {
                throw SnapshotStateException("frame $index operand $slot does not match $expected")
            }
        }
    }
    if (local) return module.visitStackMaps(points, ::validate)
    // A detached continuation can alternate between modules. Batch by module and
    // validate each frame against its original neighbour in the complete stack.
    for ((owner, indices) in frames.indices.groupBy { frames[it].guest.instance.module }) {
        owner.visitStackMaps(indices.map(points::get)) { i, state -> validate(indices[i], state) }
    }
}

private fun Instance.validateFrameState(
    index: Int,
    frame: GuestCallFrame,
    locals: List<Value>,
    state: InstructionState,
) {
    if (!state.reachable) throw SnapshotStateException("frame $index cannot resume at an unreachable instruction")
    val controls = frame.controls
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
    target: Instance,
): Int {
    val call = control.body.getOrNull(control.pc - 1)
    if (call !is Instr.Resume && (call !is Instr.CallSite || call.tail)) {
        throw SnapshotStateException("frame $index is not waiting at a returning call")
    }
    val expected = when (call) {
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
        is Instr.Resume -> module.continuationType(call.typeIndex)
    }.results
    // A tail call can replace the original callee with a different signature.
    val actual = target.functionType(callee).results
    if (actual.size != expected.size || actual.indices.any {
            !valueTypeSubtypeAcross(target.module, actual[it], module, expected[it])
        }
    ) {
        throw SnapshotStateException("frame $index is waiting for incompatible call results")
    }
    return expected.size
}

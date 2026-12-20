package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Instr

internal class GuestControlFrame(
    var kind: ControlKind,
    var body: List<Instr>,
    var pc: Int,
    var stackBase: Int,
    var parameterCount: Int,
    var resultCount: Int,
    var labelArity: Int,
    var exceptionHandler: Instr.ExceptionBlock? = null,
    var caughtException: GuestException? = null,
    var bodyPlan: BodyPlan = EMPTY_BODY_PLAN,
) {
    // Only the first taken backedge after a pause should reconsider an active loop.
    var retryRegisters: Boolean = false
}

internal class GuestCallFrame(
    instance: Instance,
    var functionIndex: Int,
    type: FuncType,
    var localsBase: Int,
    var localCount: Int,
    var stackBase: Int,
    val controls: RuntimeObjectStack<GuestControlFrame>,
) {
    private var owner: Instance? = instance
    private var signature: FuncType? = type
    val instance: Instance get() = checkNotNull(owner)
    val type: FuncType get() = checkNotNull(signature)
    val functionName: String? get() = owner?.module?.nameSection?.functionNames?.get(functionIndex)

    fun bind(instance: Instance, type: FuncType) {
        owner = instance
        signature = type
    }

    fun unbind() {
        owner = null
        signature = null
    }

    val nextInstructionIndex: Int get() = controls.lastOrNull()?.pc ?: 0
    val currentInstructionIndex: Int get() = (nextInstructionIndex - 1).coerceAtLeast(0)
}

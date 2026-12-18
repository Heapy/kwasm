package io.heapy.kwasm

import io.heapy.kwasm.binary.CatchClause
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.LegacyCatch

internal enum class ControlKind {
    Function,
    Block,
    Loop,
    If,
    TryTable,
    LegacyTry,
}

internal sealed class GuestExceptionHandler {
    data class Standard(val catches: List<CatchClause>) : GuestExceptionHandler()
    data class Legacy(
        val catches: List<LegacyCatch>,
        val catchAll: List<Instr>?,
        val delegateDepth: Int?,
    ) : GuestExceptionHandler()
}

internal class GuestControlFrame(
    var kind: ControlKind,
    var body: List<Instr>,
    var pc: Int,
    var stackBase: Int,
    var parameterCount: Int,
    var resultCount: Int,
    var labelArity: Int,
    var exceptionHandler: GuestExceptionHandler? = null,
    var caughtException: GuestException? = null,
    var bodyPlan: BodyPlan = EMPTY_BODY_PLAN,
)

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

    val currentInstructionIndex: Int
        get() = (controls.lastOrNull()?.pc ?: 1) - 1
}

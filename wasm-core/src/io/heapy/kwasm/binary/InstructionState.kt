package io.heapy.kwasm.binary

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public enum class ControlKind {
    Function,
    Block,
    Loop,
    If,
    TryTable,
    LegacyTry,
}

/** PC is the next instruction, including the end of a body. Body identity scopes a site to one module. */
internal data class SourcePosition(val functionIndex: Int, val body: BodyId, val pc: Int)

internal class ControlSite(
    val position: SourcePosition,
    val height: Int,
    val isLoop: Boolean,
    val parameterCount: Int,
    val resultCount: Int,
    val labelTypes: List<ValType>,
)

internal class InstructionPoint(val position: SourcePosition, val inspect: (InstructionState) -> Unit)

/** Validator operands and initialization bits are borrowed during inspection. Detach before retaining. */
internal class InstructionState(
    val operands: List<ValType?>,
    val locals: List<ValType>,
    private val initializedLocals: BooleanArray,
    val controls: List<ControlSite>,
    val reachable: Boolean,
) {
    val position: SourcePosition get() = controls.last().position

    fun isInitialized(index: Int): Boolean = initializedLocals[index]

    fun detach(): InstructionState = InstructionState(
        operands.frozen(), locals.frozen(), initializedLocals.copyOf(), controls.frozen(), reachable,
    )

    // Repeated restores share at most one small, immutable type layout. Never retain callbacks or values.
    fun cacheableSite(): InstructionState? =
        if (locals.size + operands.size.toLong() + controls.size <= 1024) detach() else null

    fun visit(point: InstructionPoint): Boolean {
        if (position != point.position) return false
        point.inspect(this)
        return true
    }
}

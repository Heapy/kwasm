package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.InstructionPoint
import io.heapy.kwasm.binary.InstructionState
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.SourcePosition
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.inspectInstructionStates

internal fun sourcePosition(functionIndex: Int, body: List<Instr>, pc: Int): SourcePosition {
    require(pc in 0..body.size)
    return SourcePosition(functionIndex, (body as FrozenInstructions).id, pc)
}

/**
 * Each function is walked once for a batch, regardless of site order or recursion.
 * Use [InstructionState.detach] for a map that outlives the callback, e.g. a compiled exit.
 */
internal fun Module.visitStackMaps(
    sites: List<SourcePosition>,
    visit: (index: Int, map: InstructionState) -> Unit,
) {
    inspectInstructionStates(sites.mapIndexed { index, site -> InstructionPoint(site) { visit(index, it) } })
}

/** Retain [arguments] above [stackBase]. A null continuation returns from the function. */
internal class BranchTarget(
    val continuation: SourcePosition?,
    val stackBase: Int,
    val arguments: List<ValType>,
    val controlsToPop: Int,
    val loopCheckpoint: Boolean,
)

internal fun InstructionState.branchTarget(depth: Int): BranchTarget {
    require(depth in controls.indices)
    val index = controls.lastIndex - depth
    val target = controls[index]
    val next = when {
        target.isLoop -> target.position.copy(pc = 0)
        index == 0 -> null
        else -> controls[index - 1].position
    }
    return BranchTarget(
        next, target.height, target.labelTypes, if (target.isLoop) depth else depth + 1, target.isLoop,
    )
}

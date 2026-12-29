package io.heapy.kwasm.compiler

import io.heapy.kwasm.binary.ElementMode
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.ScalarFlow
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue
import io.heapy.kwasm.ir.foldInteger
import io.heapy.kwasm.ir.scalarFlow

private const val MAX_LEAF_COST = 24
private const val MAX_EXPANSION = 48

internal class ProcedurePlan(
    val values: Map<SsaValue, Long> = emptyMap(),
    val calls: Map<Int, InlineLeaf> = emptyMap(),
    val checked: Set<SsaInstruction> = emptySet(),
    val imports: Set<Int> = emptySet(),
) {
    // Every inlined call renews the countdown. At most one extra leaf can share a slice with the caller.
    val extraCost: Int = calls.values.maxOfOrNull { it.flow.cost } ?: 0
    val needsMemory: Boolean = calls.values.any { it.flow.usesMemory }
}

internal class InlineLeaf(
    val flow: ScalarFlow,
    val constants: Map<SsaValue, Long>,
    val guards: List<Pair<SsaValue, Long>>,
)

private fun SsaValue.bits(values: Map<SsaValue, Long>): Long? = if (name == 0) literal else values[this]

internal fun Module.constant(row: SsaInstruction, values: Map<SsaValue, Long>): Long? {
    if (row.op != SsaOp.GlobalRead) return row.foldInteger(values)
    val global = globals.getOrNull(row.immediate.toInt() - importedGlobalCount) ?: return null
    if (global.type.mutability != Mutability.CONST) return null
    return when (val init = global.init.singleOrNull()) {
        is Instr.I32Const -> init.value.toLong()
        is Instr.I64Const -> init.value
        else -> null
    }
}

/** The active segment is only a prediction. A guarded call still checks the current slot and defining instance. */
private fun Module.predict(call: SsaInstruction, values: Map<SsaValue, Long>): Int? {
    if (call.opcode == 0x14) return null // type index, never a direct function index
    val table = call.tableIndex ?: return call.immediate.toInt()
    val selector = call.inputs.last()
    if (selector.type != ValType.I32) return null
    val slot = selector.bits(values)?.toUInt()?.toLong() ?: return null
    for (segment in elementSegments.asReversed()) {
        val active = segment.mode as? ElementMode.Active ?: continue
        if (table != active.tableIndex) continue
        val init = active.offset.singleOrNull() as? Instr.I32Const ?: continue
        val relative = slot - init.value.toUInt().toLong()
        if (relative < 0 || relative >= segment.exprs.size) continue
        val target = (segment.exprs[relative.toInt()].singleOrNull() as? Instr.RefFunc)?.funcIndex ?: return null
        val local = functions.getOrNull(target - importedFunctionCount) ?: return null
        return target.takeIf { local.typeIndex == call.immediate.toInt() }
    }
    return null
}

private class Candidate(
    val block: Int, val target: Int, val call: SsaInstruction, val facts: Map<SsaValue, Long>,
)

internal fun Module.procedurePlan(
    flow: ScalarFlow, passes: ModulePasses, profile: CompilationProfile?,
): ProcedurePlan {
    if (!passes.inlineLeaves && !passes.constants && !passes.redundantChecks && !passes.guardedImports) return ProcedurePlan()
    val constants = mutableMapOf<SsaValue, Long>()
    val redundant = mutableSetOf<SsaInstruction>()
    val sites = mutableListOf<Candidate>()
    val imports = mutableSetOf<Int>()
    for (block in flow.blocks) {
        // Facts never cross a side entry, a branch or an unguarded call.
        val checked = mutableMapOf<SsaValue, Long>()
        for (row in block.instructions) {
            if (passes.constants || passes.inlineLeaves && passes.guardedTables) {
                constant(row, constants)?.let { constants[row.outputs.single()] = it }
            }
            if (passes.redundantChecks && row.op == SsaOp.Copy) {
                checked[row.inputs.single()]?.let { checked[row.outputs.single()] = it }
            }
            if (passes.redundantChecks && row.accessWidth > 0) {
                val base = row.inputs.first()
                val extent = row.immediate + row.accessWidth
                if ((checked[base] ?: 0) >= extent) redundant += row else checked[base] = extent
            }
            if (row.op != SsaOp.Call) continue
            if (passes.guardedImports && row.tableIndex == null && row.immediate < importedFunctionCount &&
                row.inputs.isEmpty() && row.outputs.singleOrNull()?.type == ValType.I32
            ) {
                imports += block.index
                continue
            }
            if (!passes.inlineLeaves || row.tableIndex != null && !passes.guardedTables) continue
            val target = predict(row, constants) ?: continue
            if (target < importedFunctionCount || target == flow.functionIndex || profile?.weight(target) == 0L) continue
            sites += Candidate(block.index, target, row, checked)
        }
    }
    if (profile != null) sites.sortByDescending { profile.weight(it.target) }
    var budget = MAX_EXPANSION
    val inline = mutableMapOf<Int, InlineLeaf>()
    for (site in sites) {
        if (budget <= 0) break
        val body = functions[site.target - importedFunctionCount]
        if (body.body.size > minOf(budget, MAX_LEAF_COST)) continue
        val callee = scalarFlow(site.target) ?: continue
        if (GeneratorTypes.Integers.unsupported(callee) != null || callee.cost !in 1..minOf(budget, MAX_LEAF_COST) ||
            callee.blocks.size != 1 || callee.signature.results.size > 1
        ) continue
        val leaf = leaf(callee, site, passes, constants) ?: continue
        budget -= callee.cost
        inline[site.block] = leaf
    }
    return ProcedurePlan(if (passes.constants) constants else emptyMap(), inline, redundant, imports)
}

/**
 * Admit loads only from an argument or a literal. Prove them all before the call
 * checkpoint, or leave at the call so the VM reports the callee and its exact fault.
 */
private fun Module.leaf(
    callee: ScalarFlow, site: Candidate, passes: ModulePasses, caller: Map<SsaValue, Long>,
): InlineLeaf? {
    val block = callee.blocks.single()
    if (block.instructions.lastOrNull()?.op != SsaOp.Return) return null
    val copies = mutableMapOf<SsaValue, SsaValue>()
    val known = mutableMapOf<SsaValue, Long>()
    val guards = mutableListOf<Pair<SsaValue, Long>>()
    for (parameter in block.parameters) {
        val actual = if (parameter.slot < callee.signature.params.size) site.call.inputs[parameter.slot]
        else SsaValue(0, -1, parameter.type)
        copies[parameter] = actual
        if (passes.constants) actual.bits(caller)?.let { known[parameter] = it }
    }
    for (row in block.instructions.dropLast(1)) {
        fun origin() = row.inputs.first().let { if (it.name == 0) it else copies[it] }
        when (row.op) {
            SsaOp.Numeric, SsaOp.Match, SsaOp.GlobalRead, SsaOp.Constant, SsaOp.Select ->
                if (row.recovery != null) return null
            SsaOp.Copy -> origin()?.let { copies[row.outputs.single()] = it }
            SsaOp.Load -> {
                val base = origin() ?: return null
                val extent = row.immediate + row.accessWidth
                if ((site.facts[base] ?: 0L) < extent) guards += base to extent
            }
            else -> return null
        }
        if (passes.constants) constant(row, known)?.let { known[row.outputs.single()] = it }
    }
    val required = if (passes.redundantChecks) {
        guards.groupBy({ it.first }, { it.second }).map { (base, ends) -> base to ends.max() }
    } else guards
    return InlineLeaf(callee, known, required)
}

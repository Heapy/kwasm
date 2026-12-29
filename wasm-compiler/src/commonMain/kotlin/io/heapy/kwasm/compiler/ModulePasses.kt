package io.heapy.kwasm.compiler

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module

/** Each flag is independent, except that guarded table calls also require leaf inlining. */
@InternalKwasmApi
public data class ModulePasses(
    public val inlineLeaves: Boolean = true,
    public val constants: Boolean = true,
    public val deadFunctions: Boolean = true,
    public val redundantChecks: Boolean = true,
    public val guardedTables: Boolean = true,
    public val guardedImports: Boolean = true,
    public val loopsOnly: Boolean = false,
) {
    internal fun options() = buildString {
        if (inlineLeaves) append(",inline")
        if (constants) append(",constants")
        if (deadFunctions) append(",dce")
        if (redundantChecks) append(",checks")
        if (inlineLeaves && guardedTables) append(",tables")
        if (guardedImports) append(",imports")
        if (loopsOnly) append(",loops")
    }

    public companion object {
        public val None: ModulePasses = ModulePasses(
            inlineLeaves = false, constants = false, deadFunctions = false, redundantChecks = false,
            guardedTables = false, guardedImports = false,
        )
    }
}

/** Roots include potential table targets and escaped references even when initialization is passive. */
internal fun Module.reachableFunctions(): Set<Int> {
    val live = mutableSetOf<Int>()
    val work = ArrayDeque<List<Instr>>()
    fun visit(index: Int) {
        if (live.add(index) && index >= importedFunctionCount) work.addLast(functions[index - importedFunctionCount].body)
    }
    startFunction?.let(::visit)
    for (export in exports) (export.desc as? ExportDesc.Function)?.let { visit(it.index) }
    for (segment in elementSegments) work.addAll(segment.exprs)
    for (global in globals) work.addLast(global.init)
    for (table in tables) work.addLast(table.init)
    while (work.isNotEmpty()) {
        for (instruction in work.removeLast()) when (instruction) {
            is Instr.Call -> visit(instruction.funcIndex)
            is Instr.RefFunc -> visit(instruction.funcIndex)
            is Instr.Block -> work.addLast(instruction.body)
            is Instr.Loop -> work.addLast(instruction.body)
            is Instr.If -> {
                work.addLast(instruction.thenBody)
                work.addLast(instruction.elseBody)
            }
            is Instr.ExceptionBlock -> {
                work.addLast(instruction.body)
                if (instruction is Instr.LegacyTry) {
                    for (handler in instruction.catches) work.addLast(handler.body)
                    instruction.catchAll?.let(work::addLast)
                }
            }
            else -> Unit
        }
    }
    return live
}

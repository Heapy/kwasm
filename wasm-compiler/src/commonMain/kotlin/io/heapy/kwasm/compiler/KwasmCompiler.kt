package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompilationId
import io.heapy.kwasm.CompilationSpec
import io.heapy.kwasm.CompiledLayout
import io.heapy.kwasm.CompiledPoint
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.ManagedLayout
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.compilationId
import io.heapy.kwasm.ir.MAX_INDEXED_ACCESS_COST
import io.heapy.kwasm.ir.ScalarFailure
import io.heapy.kwasm.ir.ScalarFlow
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaPosition
import io.heapy.kwasm.ir.scalarFlow

@InternalKwasmApi
public enum class Refusal {
    ImportedFunction, UnsupportedBody, UnsupportedType, UnsupportedOperation, CodeSize, Budget, Cold,
    Unreachable, NoClosedLoop,
}

@InternalKwasmApi
public sealed interface Compilation<out T> {
    public data class Emitted<T>(public val output: T, public val bytes: Int) : Compilation<T>
    public data class Declined(public val reason: Refusal) : Compilation<Nothing>
}

/** An absolute function index and, for isolated loops, the path accepted by [KwasmCompiler.compileRegion]. */
@InternalKwasmApi
public data class CompilationSite(public val function: Int, public val path: List<Int> = emptyList())

@InternalKwasmApi
public enum class CompilationStage { Lowering, Compiler, Generator }

/** [site] is the requested region. [at] points into the failing body inside that region. */
@InternalKwasmApi
public data class CompilationIssue(
    public val moduleSha256: String, public val site: CompilationSite, public val stage: CompilationStage,
    public val reason: Refusal, public val at: ScalarFailure,
)

@InternalKwasmApi
public class ModuleCompilation<T>(
    public val id: CompilationId,
    public val regions: Map<CompilationSite, Compilation<T>>,
    public val ignoredProfile: Boolean = false,
) {
    public val refusals: Map<Refusal, Int> get() = regions.values.filterIsInstance<Compilation.Declined>()
        .groupingBy { it.reason }.eachCount()
    public val emitted: List<T> get() = regions.values.mapNotNull { (it as? Compilation.Emitted)?.output }
}

/** Inputs to an AOT or JIT backend. The module has already been decoded and validated. */
@InternalKwasmApi
public class RegionPlan internal constructor(
    public val key: CodeKey,
    public val flow: ScalarFlow,
    public val loops: Map<Int, LoopSchedule>,
    public val layout: CompiledLayout,
    /** Maps the runtime entry number to an SSA block. */
    public val entryBlocks: List<Int>,
    private val exits: List<IntArray>,
    internal val procedures: ProcedurePlan,
) {
    public fun exit(block: Int, instruction: Int): Int = exits[block][instruction].also { check(it > 0) }
}

@InternalKwasmApi
public interface CodeGenerator<T> {
    public val types: GeneratorTypes get() = GeneratorTypes.Integers
    public val terminalExits: Boolean get() = false
    public val managedCalls: ManagedCalls get() = ManagedCalls.Dispatch
    public val spec: CompilationSpec
    public val passes: LoopPasses
    public val modulePasses: ModulePasses get() = ModulePasses.None
    /** Necessary condition for loop entries. A loop has its own signature inside the caller's frame. */
    public fun acceptsLocals(parameters: List<ValType>, declared: List<ValType>): Boolean =
        parameters.all(types::supports) && declared.all(types::supports)

    public fun emit(plan: RegionPlan): Compilation<T>
}

/** Reuse the same decoded module for any mix of ahead-of-time and on-demand requests. */
@InternalKwasmApi
public class KwasmCompiler<T>(
    private val module: Module,
    private val generator: CodeGenerator<T>,
    private val report: ((CompilationIssue) -> Unit)? = null,
) {
    public val id: CompilationId = module.compilationId(generator.spec)

    /** [path] contains parent instruction indices, complemented to select an else arm. */
    public fun compileRegion(function: Int, path: List<Int>): Compilation<T> = compile(function, path, null)

    private fun decline(
        function: Int, path: List<Int>, reason: Refusal, stage: CompilationStage = CompilationStage.Compiler,
        at: ScalarFailure? = null,
    ): Compilation.Declined {
        report?.invoke(CompilationIssue(
            id.moduleSha256, CompilationSite(function, path.toList()), stage, reason,
            at ?: ScalarFailure(path.toList(), -1, null, reason.name),
        ))
        return Compilation.Declined(reason)
    }

    private fun compile(function: Int, path: List<Int>, profile: CompilationProfile?): Compilation<T> {
        require(function in 0 until module.importedFunctionCount + module.functions.size)
        if (function < module.importedFunctionCount) return decline(function, path, Refusal.ImportedFunction)
        var failed: ScalarFailure? = null
        val flow = module.scalarFlow(function, path, references = generator.types.references,
            terminalExits = generator.terminalExits,
            onFailure = if (report != null) { issue -> failed = issue } else null)
            ?: return decline(function, path, Refusal.UnsupportedBody, CompilationStage.Lowering, failed)
        generator.types.unsupported(flow)?.let { failure ->
            return decline(function, path, Refusal.UnsupportedType, CompilationStage.Generator,
                failure.copy(path = path + failure.path))
        }
        val policy = generator.modulePasses
        if (policy.loopsOnly && flow.loops.isEmpty()) return decline(function, path, Refusal.NoClosedLoop)
        val procedures = module.procedurePlan(flow, policy, profile)
        if (policy.loopsOnly) for (block in flow.blocks) {
            if (block.index in procedures.calls || block.index in procedures.imports) continue
            val exit = block.instructions.firstOrNull { it.op == SsaOp.Call || it.op == SsaOp.Resume } ?: continue
            return decline(function, path, Refusal.NoClosedLoop, at = ScalarFailure(
                path + exit.position.parents, exit.position.pc, exit.opcode, exit.op.name,
            ))
        }
        val managed = if (generator.types.references && flow.hasReferences()) {
            ManagedLayout(flow.locals.types(), generator.managedCalls)
        } else null
        val result = generator.emit(flow.plan(id, generator.passes, procedures, managed, path))
        return if (result is Compilation.Declined) decline(function, path, result.reason, CompilationStage.Generator)
            else result
    }

    public fun compileFunction(function: Int): Compilation<T> = compileRegion(function, emptyList())

    /**
     * Compile all local functions or a selection of [sites]. Isolated loops can share one
     * registry and budget even when their enclosing function cannot be compiled.
     * [codeBudgetBytes] bounds emitted methods, excluding the registry and recovery metadata.
     */
    public fun compileModule(
        profile: CompilationProfile? = null,
        codeBudgetBytes: Int = Int.MAX_VALUE,
        sites: Iterable<CompilationSite> = module.functions.indices.map { CompilationSite(it + module.importedFunctionCount) },
    ): ModuleCompilation<T> {
        require(codeBudgetBytes >= 0)
        val matching = profile?.takeIf { it.moduleSha256 == id.moduleSha256 }
        val reachable = if (generator.modulePasses.deadFunctions) module.reachableFunctions() else null
        val order = if (matching == null) sites else sites.sortedByDescending { matching.weight(it) }
        val regions = mutableMapOf<CompilationSite, Compilation<T>>()
        var remaining = codeBudgetBytes
        for (requested in order) {
            val site = requested.copy(path = requested.path.toList())
            if (site in regions) continue
            val index = site.function
            require(index in 0 until module.importedFunctionCount + module.functions.size)
            regions[site] = when {
                index < module.importedFunctionCount -> decline(index, site.path, Refusal.ImportedFunction)
                reachable != null && index !in reachable -> decline(index, site.path, Refusal.Unreachable)
                matching != null && matching.weight(site) == 0L -> decline(index, site.path, Refusal.Cold)
                remaining == 0 -> decline(index, site.path, Refusal.Budget)
                else -> when (val result = compile(index, site.path, matching)) {
                    is Compilation.Declined -> result
                    is Compilation.Emitted -> if (result.bytes > remaining) decline(index, site.path, Refusal.Budget)
                        else result.also { remaining -= it.bytes }
                }
            }
        }
        return ModuleCompilation(id, regions, ignoredProfile = matching == null && profile != null)
    }
}

@InternalKwasmApi
public enum class GeneratorTypes(public val references: Boolean) {
    Integers(false), Managed(true);

    internal fun supports(type: ValType): Boolean =
        type == ValType.I32 || type == ValType.I64 || references && type is RefType

    internal fun unsupported(flow: ScalarFlow): ScalarFailure? {
        if (!flow.locals.all(::supports) || !flow.signature.results.all(::supports)) {
            return ScalarFailure(emptyList(), -1, null, "SignatureOrLocals")
        }
        for (block in flow.blocks) {
            if (!block.stack.all(::supports)) {
                return ScalarFailure(block.start.parents, block.start.pc, null, "EntryStack")
            }
            for (row in block.instructions) {
                if (row.op == SsaOp.Simd || !references && row.op == SsaOp.Reference ||
                    row.inputs.any { !supports(it.type) } || row.outputs.any { !supports(it.type) } ||
                    row.recovery.orEmpty().any { !supports(it.type) }
                ) return ScalarFailure(row.position.parents, row.position.pc, row.opcode, row.op.name)
            }
        }
        return null
    }
}

private fun List<ValType>.types(): String = joinToString("") {
    when (it) {
        ValType.I32 -> "i"
        ValType.I64 -> "l"
        is RefType -> "r"
        else -> error("unsupported compiled type $it")
    }
}

private fun SsaPosition.point(types: List<ValType>): CompiledPoint = CompiledPoint(
    body, pc, types.types(), IntArray(parents.size * 2) { if (it % 2 == 0) parents[it / 2] else bases[it / 2] },
)

private fun ScalarFlow.hasReferences(): Boolean =
    locals.any { it is RefType } || signature.results.any { it is RefType } || blocks.any { block ->
        block.stack.any { it is RefType } || block.instructions.any {
            it.op == SsaOp.Reference || it.inputs.any { input -> input.type is RefType } ||
                it.outputs.any { result -> result.type is RefType }
        }
    }

internal fun ScalarFlow.plan(
    id: CompilationId, passes: LoopPasses, procedures: ProcedurePlan, managed: ManagedLayout?,
    path: List<Int> = emptyList(),
): RegionPlan {
    val entries = mutableSetOf(0)
    val exits = mutableListOf<CompiledPoint>()
    for (loop in loops) entries += loop.header
    val exitIds = blocks.map { block ->
        IntArray(block.instructions.size) { i ->
            val row = block.instructions[i]
            if (row.op == SsaOp.Call) entries += block.successors.single().target
            val operands = row.recovery ?: return@IntArray 0
            exits += row.position.point(operands.map { it.type })
            exits.size
        }
    }
    val ordered = entries.sorted()
    val layout = CompiledLayout(
        functionIndex, locals.size, peak,
        cost + maxOf(procedures.extraCost, if (managed?.calls == ManagedCalls.Inline) MAX_INDEXED_ACCESS_COST else 0),
        usesMemory || procedures.needsMemory,
        signature.results.types(),
        ordered.map { blocks[it].start.point(blocks[it].stack) }, exits, managed, path.toIntArray(),
    )
    return RegionPlan(CodeKey(id, functionIndex, layout.root), this, optimizeLoops(passes), layout, ordered, exitIds, procedures)
}

package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompilationSpec
import io.heapy.kwasm.CompiledLayout
import io.heapy.kwasm.CompiledLoop
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.CountedKernel
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp

@InternalKwasmApi
public enum class NativeBackend { C, LLVM, Clang, Patch }

/** The C and LLVM emitters consume exactly the same guarded SSA. All supported targets are little-endian. */
@InternalKwasmApi
public class NativeGenerator(
    private val backend: NativeBackend,
    target: String,
    canonicalizeNaNs: Boolean = false,
) : CodeGenerator<NativeRegion> {
    init {
        require(target in TARGETS)
        require(backend == NativeBackend.C || backend == NativeBackend.LLVM || !target.startsWith("ios"))
    }

    override val spec: CompilationSpec = CompilationSpec(
        backend = "native-" + backend.name.lowercase(), target = target,
        canonicalizeNaNs = canonicalizeNaNs, options = "counted-i32",
    )
    override val passes: LoopPasses = LoopPasses()

    override fun acceptsLocals(parameters: List<ValType>, declared: List<ValType>): Boolean =
        (backend != NativeBackend.Patch || hasPatchFrame(parameters.size + declared.size)) &&
            parameters.all { it == ValType.I32 } && declared.all { it == ValType.I32 }

    override fun emit(plan: RegionPlan): Compilation<NativeRegion> {
        val loop = plan.countedBody() ?: return Compilation.Declined(Refusal.UnsupportedBody)
        val symbol = when (backend) {
            NativeBackend.Clang -> "kwasm_kernel"
            else -> "kwasm_${backend.name.lowercase()}_${plan.key.id.moduleSha256}_${plan.key.function}_${plan.key.body}"
        }
        val text = when (backend) {
            NativeBackend.LLVM -> loop.llvm(symbol)
            NativeBackend.C, NativeBackend.Clang -> loop.c(symbol)
            NativeBackend.Patch -> ""
        }
        val patch = if (backend == NativeBackend.Patch) {
            loop.patchSite() ?: return Compilation.Declined(Refusal.UnsupportedOperation)
        } else null
        val region = NativeRegion(plan.layout, symbol, text, patch, loop)
        return Compilation.Emitted(region, maxOf(1, text.length))
    }

    private companion object {
        val TARGETS = setOf("macosArm64", "linuxArm64", "linuxX64", "iosArm64", "iosSimulatorArm64")
    }
}

@InternalKwasmApi
public class NativeRegion internal constructor(
    public val layout: CompiledLayout,
    public val symbol: String,
    public val source: String,
    public val patch: PatchSite?,
    internal val loop: NativeBody,
) {
    public fun bind(kernel: CountedKernel): CompiledRegion {
        val iv = loop.induction
        val code = CompiledLoop(iv.initial.slot, iv.limit.slot, iv.limit.literal.toInt(), iv.step, iv.comparison,
            loop.extent, loop.cost, loop.branch.costBefore, loop.exit, kernel)
        return CompiledRegion(layout, code)
    }
}

/** [firstKernel] indexes the host's nativeKernel(Int) table of statically linked entry points. */
@InternalKwasmApi
public fun ModuleCompilation<NativeRegion>.nativeSources(
    packageName: String, objectName: String, firstKernel: Int,
): Map<String, String> {
    require(firstKernel >= 0 && id.spec.backend in setOf("native-c", "native-llvm"))
    var index = firstKernel
    return registrySources(packageName, objectName) {
        val loop = it.loop
        val iv = loop.induction
        val values = listOf(iv.initial.slot, iv.limit.slot, iv.limit.literal.toInt(), iv.step, iv.comparison)
            .joinToString { n -> literal(n.toLong(), ValType.I32) }
        val code = "CompiledLoop($values, ${loop.extent}L, ${loop.cost}, ${loop.branch.costBefore}, " +
            "${loop.exit}, nativeKernel(${index++}))"
        RegistryEntry(it.layout, "run${it.layout.function}_${it.layout.root}", code)
    }
}

internal class NativeBody(
    val locals: Int,
    val operations: List<SsaInstruction>,
    val induction: Induction,
    val extent: Long,
    val cost: Int,
    val branch: SsaInstruction,
    val exit: Int,
) {
    val slots = maxOf(locals, (operations.maxOfOrNull { it.outputs.singleOrNull()?.slot ?: -1 } ?: -1) + 1)
}

private fun RegionPlan.countedBody(): NativeBody? {
    if (flow.kind != ControlKind.Loop || flow.blocks.size != 2 || entryBlocks != listOf(0) ||
        flow.signature.params.isNotEmpty() || flow.signature.results.isNotEmpty() ||
        flow.locals.any { it != ValType.I32 }
    ) return null
    val block = flow.blocks.first()
    val schedule = loops[0] ?: return null
    val induction = schedule.induction ?: return null
    val branch = block.instructions.last()
    if (branch.op != SsaOp.Branch || block.successors.map { it.target } != listOf(0, 1) ||
        branch.costBefore !in 0 until block.cost || flow.blocks.last().cost != 0 ||
        flow.blocks.last().instructions.singleOrNull()?.op != SsaOp.Return
    ) return null
    val ops = block.instructions.dropLast(1)
    for (op in ops) {
        if (op.inputs.any { it.type != ValType.I32 } || op.outputs.any { it.type != ValType.I32 }) return null
        when (op.op) {
            SsaOp.Copy, SsaOp.Constant -> Unit
            SsaOp.Load, SsaOp.Store -> if (op.inputs.first() != induction.initial || schedule.extent == 0L ||
                op.immediate !in 0L..schedule.extent - op.accessWidth) return null
            SsaOp.Numeric -> if (op.opcode !in 0x6a..0x6c && op.opcode !in 0x71..0x78) return null
            else -> return null
        }
    }
    return NativeBody(flow.locals.size, ops, induction, schedule.extent, block.cost, branch, exit(0, ops.size))
}

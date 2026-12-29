package io.heapy.kwasm.ir

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.scalarAccess

/** Positions are relative to the compiled root. A complemented parent PC enters the else arm. */
@InternalKwasmApi
public data class SsaPosition(
    public val body: Int,
    public val pc: Int,
    public val parents: List<Int>,
    public val bases: List<Int>,
)

/** Positive names are definitions, negative names are parameters. Zero denotes a literal. */
@InternalKwasmApi
public data class SsaValue(
    public val name: Int,
    public val slot: Int,
    public val type: ValType,
    public val literal: Long = 0,
)

@InternalKwasmApi
public enum class SsaOp {
    Constant, Copy, Numeric, Match, Select, GlobalRead, GlobalWrite, Load, Store, Simd,
    Jump, Branch, Table, Return, Call, Resume, Reference,
}

/** Reads can trap even when their result is dead. Only Pure rows can be dropped unconditionally. */
@InternalKwasmApi
public enum class SsaEffect(public val mayTrap: Boolean, public val readsMutable: Boolean) {
    Pure(false, false), Checked(true, false), MutableRead(false, true), CheckedRead(true, true),
    Write(false, false), CheckedWrite(true, false), Call(true, true), Control(false, false),
}

/**
 * [costBefore] counts source instructions from the block entry, including eliminated copies.
 * [recovery] gives the live operand stack before an observable operation. Locals keep fixed slots.
 */
@InternalKwasmApi
public data class SsaInstruction(
    public val op: SsaOp,
    public val opcode: Int,
    public val immediate: Long,
    public val inputs: List<SsaValue>,
    public val outputs: List<SsaValue>,
    public val position: SsaPosition,
    public val costBefore: Int,
    public val cost: Int,
    public val recovery: List<SsaValue>?,
    /** Only call_indirect has a table. Its immediate is the expected type index. */
    public val tableIndex: Int? = null,
    /** Immutable descriptor whose type indices belong to [ScalarFlow.module]. */
    public val reference: Instr? = null,
    public val effect: SsaEffect = SsaEffect.Pure,
) {
    public val accessWidth: Int get() = if (op == SsaOp.Load || op == SsaOp.Store) checkNotNull(scalarAccess(opcode)).width else 0
}

/** A target of -1 leaves an isolated loop at the source branch. Table cases precede the default. */
@InternalKwasmApi
public data class SsaEdge(
    public val source: Int,
    public val target: Int,
    public val arguments: List<SsaValue>,
) {
    public val backedge: Boolean get() = target in 0..source
}

@InternalKwasmApi
public data class SsaBlock(
    public val index: Int,
    public val start: SsaPosition,
    public val stack: List<ValType>,
    public val parameters: List<SsaValue>,
    public val instructions: List<SsaInstruction>,
    public val cost: Int,
    public val predecessors: List<Int>,
    /** Taken before fallthrough. The last table successor is the default. */
    public val successors: List<SsaEdge>,
    public val immediateDominator: Int,
)

@InternalKwasmApi
public data class NaturalLoop(
    public val header: Int,
    public val latches: List<Int>,
    public val members: Set<Int>,
    public val exits: List<SsaEdge>,
)

/** Store-independent compiler input. The interpreter and register VM do not retain this analysis. */
@InternalKwasmApi
public class ScalarFlow internal constructor(
    public val module: Module,
    public val functionIndex: Int,
    public val kind: ControlKind,
    public val signature: FuncType,
    public val locals: List<ValType>,
    public val peak: Int,
    public val cost: Int,
    public val usesMemory: Boolean,
    public val blocks: List<SsaBlock>,
    public val loops: List<NaturalLoop>,
) {
    public fun dominates(dominator: Int, block: Int): Boolean {
        require(dominator in blocks.indices && block in blocks.indices)
        var at = block
        while (at > dominator) at = blocks[at].immediateDominator
        return at == dominator
    }
}

/** An empty path selects a function. Otherwise the last instruction in [path] must be a loop. */
@InternalKwasmApi
public fun Module.scalarFlow(
    functionIndex: Int, path: List<Int> = emptyList(), cacheIr: Boolean = true,
    references: Boolean = false, terminalExits: Boolean = false, onFailure: ((ScalarFailure) -> Unit)? = null,
): ScalarFlow? {
    val (body, type) = scalarRoot(functionIndex, path) ?: run {
        onFailure?.invoke(ScalarFailure(path.toList(), -1, null, "Root"))
        return null
    }
    val kind = if (path.isEmpty()) ControlKind.Function else ControlKind.Loop
    val cursor = if (onFailure == null) null else LoweringCursor()
    val flow = scalarFlow(functionIndex, body, kind, type, cacheIr, cursor, references, terminalExits)
    if (flow == null && cursor != null) onFailure?.invoke(cursor.failure(path))
    return flow
}

/** PC -1 denotes a body-wide constraint, such as a signature or instruction limit. */
@InternalKwasmApi
public data class ScalarFailure(
    public val path: List<Int>, public val pc: Int, public val opcode: Int?, public val operation: String,
)

/** Update only at committed source positions. Speculative lookahead must not move this cursor. */
internal class LoweringCursor {
    private var scope: ScalarScope? = null
    private var pc = -1

    fun at(scope: ScalarScope, pc: Int) {
        this.scope = scope
        this.pc = pc
    }

    fun failure(path: List<Int>): ScalarFailure {
        val body = scope ?: return ScalarFailure(path.toList(), -1, null, "SignatureOrLimit")
        val instruction = body.body.getOrNull(pc)
        return ScalarFailure(path + body.position(pc).parents, pc, instruction?.opcode,
            if (instruction == null) "BodyLimitOrShape" else instruction::class.simpleName ?: "Instruction")
    }
}

internal fun Module.scalarRoot(
    functionIndex: Int, path: List<Int>, visitLoop: ((Int) -> Unit)? = null,
): Pair<List<Instr>, BlockType>? {
    var body = functions.getOrNull(functionIndex - importedFunctionCount)?.body ?: return null
    var type: BlockType = BlockType.Empty
    for ((i, encoded) in path.withIndex()) {
        val pc = if (encoded < 0) encoded.inv() else encoded
        val control = body.getOrNull(pc) ?: return null
        if (encoded < 0 && control !is Instr.If || i == path.lastIndex && control !is Instr.Loop) return null
        body = when (control) {
            is Instr.If -> if (encoded < 0) control.elseBody else control.thenBody
            is Instr.Block -> control.body
            // A selected loop owns no handlers above its header. They stay live in the VM.
            is Instr.ExceptionBlock -> control.body
            is Instr.Loop -> control.body.also {
                type = control.blockType
                visitLoop?.invoke((it as FrozenInstructions).id.ordinal)
            }
            else -> return null
        }
    }
    return body to type
}

internal fun Module.scalarFlow(
    functionIndex: Int, body: List<Instr>, kind: ControlKind, type: BlockType, cacheIr: Boolean,
    cursor: LoweringCursor? = null, references: Boolean = false, terminalExits: Boolean = false,
): ScalarFlow? {
    if (body.size > MAX_INSTRUCTIONS) return null
    val code = if (cacheIr) ExecutableBody(body as FrozenInstructions) else null
    val graph = lowerScalarBody(functionIndex, body, kind, code, foldExtraction = false, type,
        dispatchCalls = true, cursor = cursor, references = references, terminalExits = terminalExits)
        ?: return null
    return graph.controlFlow(this, functionIndex)
}

internal fun ScalarRow.position(): SsaPosition = scope.position(pc)

private fun ScalarScope.position(pc: Int): SsaPosition {
    val bases = mutableListOf<Int>()
    val parents = buildList {
        var scope = this@position
        while (true) {
            val parent = scope.parent ?: break
            bases += scope.base
            val pc = scope.enteredAt
            val instruction = parent.body[pc]
            add(if (instruction is Instr.If && instruction.elseBody === scope.body) pc.inv() else pc)
            scope = parent
        }
        reverse()
    }
    return SsaPosition((body as FrozenInstructions).id.ordinal, pc, parents, bases.asReversed())
}

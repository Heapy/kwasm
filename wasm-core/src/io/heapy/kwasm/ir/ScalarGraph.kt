package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import kotlin.jvm.JvmInline

/** Temporary control-flow graph. Labels address the original rows until register allocation. */
internal class ScalarGraph(
    val rows: MutableList<ScalarRow>,
    val tables: List<List<ScalarLabel>>,
    val targets: Int,
    val outer: ScalarLabel,
    val root: ScalarScope,
    val locals: Int,
    val retained: RetainedLocals?,
    val peak: Int,
    val instructions: Int,
    val usesMemory: Boolean,
    val recursive: Boolean,
    val domain: ScalarDomain,
    val hasLoop: Boolean,
) {
    val mixed: Boolean get() = domain != ScalarDomain.I32
    val constants = mutableListOf<ScalarRow>()
}

/** Keep vector width and scalar floating-point semantics even if a use is folded away. */
internal enum class ScalarDomain(val vectors: Boolean = false, val floating: Boolean = false) {
    I32, INTEGERS, FLOATING(floating = true), VECTOR(vectors = true), VECTOR_FLOAT(vectors = true, floating = true);

    fun include(type: ValType): ScalarDomain = when (type) {
        ValType.I32 -> this
        ValType.I64 -> if (this == I32) INTEGERS else this
        ValType.F32, ValType.F64 -> if (vectors) VECTOR_FLOAT else FLOATING
        ValType.V128 -> if (floating) VECTOR_FLOAT else VECTOR
        is RefType -> this // separate managed slots in a reference-capable flow
    }
}

/** References stay in the guest frame. Two masks cover all 128 possible locals. */
internal class RetainedLocals {
    private var low = 0L
    private var high = 0L

    fun add(slot: Int) {
        if (slot < 64) low = low or (1L shl slot)
        else high = high or (1L shl (slot - 64))
    }

    operator fun contains(slot: Int): Boolean =
        (if (slot < 64) low else high) and (1L shl (slot and 63)) != 0L
}

internal class ScalarLabel(val arity: Int, val base: Int = 0, var address: Int = -1) {
    var offset = 0
    var row = -1

    fun needsTransfer(top: Int): Boolean = arity != 0 && top - arity != base

    fun transfer(locals: Int, top: Int): Int =
        if (needsTransfer(top)) ScalarTransfer(locals + top - arity, locals + base, arity).bits else 0
}

internal class ScalarRow(
    val scope: ScalarScope,
    val pc: Int,
    val height: Int,
    var operation: Int,
    var destination: Int,
    var left: Int,
    var right: Int,
    val target: ScalarLabel?,
    val cost: Int,
) {
    val opcode: Int get() = operation and 255
    val after: Int get() = offset + cost
    // Numeric inputs name definitions in the original row array until the backend compacts it.
    var leftName = 0
    var rightName = 0
    var thirdName = 0
    var third = 0
    val simd: Instr.Simd get() = scope.body[pc] as Instr.Simd
    val simdArity: Int get() = simd.operation.inputs.size + if (opcode == ScalarOp.SIMD_MEMORY) 1 else 0
    var lastReads = 0
    var offset = 0
    var entry: ScalarJoin? = null
    var omitted = false
    var recovery: ByteArray? = null
}

/**
 * A join takes the live frame prefix as block parameters. A parameter with the same
 * definition on every incoming edge is just that definition. Reserve fresh names
 * for loop arguments and only the locals that can change on a backedge.
 */
internal class ScalarJoin(private val first: Int, count: Int) {
    // Zero is unbound. Definitions and block arguments always have nonzero names.
    private val names = IntArray(count)
    var lastBackedge = -1
        private set

    fun backedge(header: Int, from: Int, lastWrites: IntArray, base: Int) {
        lastBackedge = from
        for (i in lastWrites.indices) if (lastWrites[i] >= header) names[i] = first - i
        for (i in base until names.size) names[i] = first - i
    }

    fun merge(values: IntArray, transfer: ScalarTransfer) {
        for (i in names.indices) {
            val slot = if (i - transfer.destination in 0 until transfer.count) {
                transfer.source + i - transfer.destination
            } else i
            val input = values[slot]
            if (names[i] == 0) names[i] = input
            else if (names[i] != input) names[i] = first - i
        }
    }

    // After value numbering, only live local parameters have uses on incoming edges.
    fun pruneLocals(live: BooleanArray, locals: Int) {
        for (i in 0 until locals) if (!live[i]) names[i] = 0
    }

    fun addLiveLocals(live: BooleanArray, locals: Int) {
        for (i in 0 until locals) if (names[i] != 0) live[i] = true
    }

    fun enter(values: IntArray) {
        for (i in names.indices) values[i] = if (names[i] == 0) first - i else names[i]
    }
}

internal class ScalarScope(
    val body: List<Instr>,
    val parent: ScalarScope?,
    val enteredAt: Int,
    val kind: ControlKind,
    val base: Int,
    val signature: FuncType,
) {
    // Function arguments already occupy locals. Only block arguments live on the operand stack.
    val parameters: Int get() = if (kind == ControlKind.Function) 0 else signature.params.size
    val results: Int get() = signature.results.size
    val labelArity: Int get() = if (kind == ControlKind.Loop) parameters else results
}

/** Drop the intervening operands on a taken edge. Source and destination may overlap. */
@JvmInline
internal value class ScalarTransfer(val bits: Int) {
    val source: Int get() = bits and 255
    val destination: Int get() = (bits ushr 8) and 255
    val count: Int get() = bits ushr 16

    constructor(source: Int, destination: Int, count: Int) : this(source or (destination shl 8) or (count shl 16)) {
        check(destination in 0 until source && count > 0 && source + count <= MAX_REGISTERS)
    }
}

/** The register encoding reuses these opcode numbers. Pure i32 binary operations use their Wasm opcode. */
internal object ScalarOp {
    const val MOVE = 0
    const val CONST = 1
    const val CALL = 2
    const val RETURN = 3
    const val JUMP = 4
    const val IF_TRUE = 5
    const val IF_FALSE = 6
    const val LOAD = 7
    const val SKIP = 8 // planning only, carries source cost and a possible entry label
    const val STORE = 9
    const val SELECT = 10
    const val UNARY = 11
    const val TABLE = 12
    const val END = 13
    const val EXTRACT = 14
    const val MATCH = 15
    const val NUMERIC = 17
    const val CHECKED = 18
    const val RESUME = 20 // planning only, encoded as an END that publishes its own source site
    // Compiler boundary. The dispatcher performs the call and supplies its results on reentry.
    const val INVOKE = 38
    const val REFERENCE = 39 // inputs consumed in left, descriptor at the original PC

    // A SIMD row retains the immutable literal, mask or memory descriptor at the original PC.
    const val SIMD = 30
    const val SIMD_MEMORY = 31

    // Absolute global index in left, scalar type in right. Only GLOBAL_SET is an effect.
    const val GLOBAL_GET = 0x23
    const val GLOBAL_SET = 0x24

    // Arithmetic rows retain their one-byte Wasm opcode.
    const val IMMEDIATE = 0x100
    const val INVERT = 0x100 // on MATCH
    const val TRANSFER = 0x100 // on JUMP, IF_TRUE and TABLE
    const val BRANCH = 0x200
}

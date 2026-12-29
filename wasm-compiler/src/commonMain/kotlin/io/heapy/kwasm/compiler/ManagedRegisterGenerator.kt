package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompilationSpec
import io.heapy.kwasm.CompiledCode
import io.heapy.kwasm.CompiledFrame
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.ManagedFrame
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.SsaEffect
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue
import io.heapy.kwasm.ir.pureInteger

/** An opt-in register backend for the same SSA, source maps and entry protocol as Kotlin AOT. */
@InternalKwasmApi
public class ManagedRegisterGenerator(
    override val managedCalls: ManagedCalls = ManagedCalls.Dispatch,
    canonicalizeNaNs: Boolean = false,
) : CodeGenerator<CompiledRegion> {
    override val spec: CompilationSpec = CompilationSpec(
        backend = "register", canonicalizeNaNs = canonicalizeNaNs, options = "references=${managedCalls.name}",
    )
    override val passes: LoopPasses = LoopPasses.None
    override val types: GeneratorTypes = GeneratorTypes.Managed

    override fun emit(plan: RegionPlan): Compilation<CompiledRegion> {
        val layout = plan.layout
        if (layout.managed == null || layout.cost == 0) return Compilation.Declined(Refusal.UnsupportedType)
        if (layout.exits.size > 256) return Compilation.Declined(Refusal.CodeSize)
        for (block in plan.flow.blocks) for (row in block.instructions) {
            if (row.op == SsaOp.Store || row.op == SsaOp.Load || row.op == SsaOp.Simd ||
                row.op == SsaOp.Numeric && row.effect.mayTrap
            ) return Compilation.Declined(Refusal.UnsupportedOperation)
        }
        val code = RegisterEmitter(plan).emit()
        return Compilation.Emitted(CompiledRegion(layout, code), code.bytes)
    }
}

/** Only a receiver and an optional i32 index can feed a guarded read. */
internal fun SsaInstruction.receiverIndex(): Int {
    if (op != SsaOp.Call || opcode != 0x14 || outputs.size != 1 || inputs.size !in 2..3) return -1
    val receiver = inputs.indexOfFirst { it.type is RefType }
    if (receiver >= inputs.lastIndex || inputs.size == 3 && inputs[1 - receiver].type != ValType.I32) return -1
    return receiver
}

// Negative operands are literal pool indices. The high bit of a register selects the root bank.
private const val REFERENCE = 128
private const val STRIDE = 6
private const val WIDE = 1 shl 16
private const val TYPED_CALL = 1 shl 17
private const val EMPTY = -1

private class RegisterEmitter(val plan: RegionPlan) {
    private val flow = plan.flow
    private val constants = mutableListOf(0L)
    private val code = mutableListOf<Int>()
    private val blocks = IntArray(flow.blocks.size + 1)
    private val costs = IntArray(flow.blocks.size)
    private val edges = Array(flow.blocks.size) { emptyArray<Transfer>() }
    private val spills = MutableList(plan.layout.exits.size) { intArrayOf() }

    private fun constant(n: Long): Int {
        if (n == 0L) return EMPTY
        constants += n
        return -constants.size
    }

    private fun reg(slot: Int, type: ValType): Int {
        check(slot in 0 until REFERENCE)
        return if (type is RefType) slot or REFERENCE else slot
    }

    private fun operand(value: SsaValue): Int =
        if (value.name == 0) constant(value.literal) else reg(value.slot, value.type)

    private fun copies(values: List<SsaValue>, parameters: List<SsaValue>? = null): IntArray {
        val pairs = mutableListOf<Int>()
        for ((i, value) in values.withIndex()) {
            val source = operand(value)
            val destination = parameters?.let { operand(it[i]) } ?: reg(flow.locals.size + i, value.type)
            if (source == destination) continue
            // A transfer can only drop a stack prefix, reuse an unchanged local or read a literal.
            check(source < 0 || (source and 127) < flow.locals.size || (source and 127) > (destination and 127))
            pairs += destination
            pairs += source
        }
        return pairs.toIntArray()
    }

    fun emit(): RegisterCode {
        for (block in flow.blocks) {
            val index = block.index
            blocks[index] = code.size
            costs[index] = block.cost
            edges[index] = Array(block.successors.size) { i ->
                val edge = block.successors[i]
                Transfer(edge.target, if (edge.target < 0) intArrayOf()
                    else copies(edge.arguments, flow.blocks[edge.target].parameters))
            }
            for ((i, row) in block.instructions.withIndex()) {
                val out = row.outputs.singleOrNull()
                val args = row.inputs
                val recovery = row.recovery
                var tag = row.op.ordinal or ((row.opcode and 255) shl 8)
                var dest = out?.let { operand(it) } ?: EMPTY
                var a = EMPTY
                var b = EMPTY
                var c = EMPTY
                var exit = 0
                if (recovery != null) {
                    exit = plan.exit(index, i)
                    spills[exit - 1] = copies(recovery)
                }
                when (row.op) {
                    SsaOp.Return -> {
                        dest = spills.size
                        spills += copies(args)
                    }
                    SsaOp.Call -> {
                        val receiver = row.receiverIndex()
                        if (receiver >= 0 && plan.layout.managed!!.calls != ManagedCalls.Dispatch) {
                            tag = tag or TYPED_CALL
                            a = operand(args.last())
                            b = operand(args[receiver])
                            if (args.size == 3) c = operand(args[1 - receiver])
                        }
                    }
                    SsaOp.Constant -> a = constant(row.immediate)
                    SsaOp.Match -> {
                        a = operand(args.single())
                        b = constant(1L shl row.immediate.toInt())
                        c = constant(row.immediate shr 32)
                    }
                    SsaOp.GlobalRead, SsaOp.GlobalWrite -> {
                        a = row.immediate.toInt()
                        if (row.op == SsaOp.GlobalWrite) b = operand(args.single())
                        if ((out ?: args.single()).type.wide) tag = tag or WIDE
                    }
                    else -> {
                        if (args.isNotEmpty()) a = operand(args[0])
                        if (args.size >= 2) b = operand(args[1])
                        if (args.size >= 3) c = operand(args[2])
                    }
                }
                code += tag
                code += dest
                code += a
                code += b
                code += c
                code += (row.costBefore shl 16) or exit
            }
        }
        blocks[flow.blocks.size] = code.size
        return RegisterCode(flow.locals.size, plan.entryBlocks.toIntArray(), blocks, costs, code.toIntArray(),
            constants.toLongArray(), edges, spills.toTypedArray())
    }
}

private class Transfer(val target: Int, val moves: IntArray)

private class RegisterCode(
    val locals: Int, val entries: IntArray, val blocks: IntArray, val costs: IntArray, val code: IntArray,
    val constants: LongArray, val edges: Array<Array<Transfer>>, val spills: Array<IntArray>,
) : CompiledCode {
    val bytes: Int get() = 8 * constants.size + 4 * (entries.size + blocks.size + costs.size + code.size +
        edges.sumOf { list -> list.sumOf { 1 + it.moves.size } } + spills.sumOf { it.size })

    private fun bits(slots: LongArray, source: Int): Long =
        if (source < 0) constants[source.inv()] else slots[source]

    private fun move(slots: LongArray, refs: Array<Value.Ref?>, dest: Int, source: Int) {
        if (dest >= REFERENCE) refs[dest - REFERENCE] = refs[source - REFERENCE]
        else slots[dest] = bits(slots, source)
    }

    private fun copy(f: CompiledFrame, moves: IntArray) {
        var i = 0
        while (i < moves.size) {
            move(f.slots, f.managed.references, moves[i], moves[i + 1])
            i += 2
        }
    }

    private fun write(slots: LongArray, managed: ManagedFrame, dest: Int) {
        if (dest >= REFERENCE) managed.references[dest - REFERENCE] = managed.reference
        else slots[dest] = managed.scalar
    }

    private fun leave(f: CompiledFrame, cost: Int, info: Int): Int {
        val exit = info and 65535
        copy(f, spills[exit - 1])
        return f.leave(cost + (info ushr 16), exit)
    }

    override fun run(frame: CompiledFrame, block: Int): Int {
        val s = frame.slots
        val m = frame.managed
        val r = m.references
        var cost = 0
        var current = entries[block]
        while (true) {
            var next = 0
            var charged = false
            var pc = blocks[current]
            val end = blocks[current + 1]
            while (pc < end) {
                val word = code[pc]
                val op = SsaOp.entries[word and 255]
                val opcode = (word ushr 8) and 255
                val dest = code[pc + 1]
                val a = code[pc + 2]
                val b = code[pc + 3]
                val c = code[pc + 4]
                val info = code[pc + 5]
                when (op) {
                    SsaOp.Constant, SsaOp.Copy -> move(s, r, dest, a)
                    SsaOp.Numeric -> s[dest] = pureInteger(opcode, bits(s, a), bits(s, b))
                    SsaOp.Select -> move(s, r, dest, if (bits(s, c) != 0L) a else b)
                    SsaOp.Match -> s[dest] = pureInteger(opcode, bits(s, a) or bits(s, b), bits(s, c))
                    SsaOp.GlobalRead -> s[dest] = if (word and WIDE != 0) frame.globalI64(a) else frame.globalI32(a).toLong()
                    SsaOp.GlobalWrite -> if (word and WIDE != 0) frame.setGlobalI64(a, bits(s, b))
                        else frame.setGlobalI32(a, bits(s, b).toInt())
                    SsaOp.Reference -> {
                        if (!m.read(info and 65535, if (a == EMPTY) null else r[a - REFERENCE], bits(s, b).toInt())) {
                            return leave(frame, cost, info)
                        }
                        write(s, m, dest)
                    }
                    SsaOp.Call -> {
                        if (word and TYPED_CALL == 0) return leave(frame, cost, info)
                        val suffix = m.call(info and 65535, cost + costs[current], (dest and 127) - locals,
                            r[a - REFERENCE], r[b - REFERENCE], bits(s, c).toInt())
                        if (suffix < 0) return leave(frame, cost, info)
                        write(s, m, dest)
                        cost = suffix
                        charged = true
                    }
                    SsaOp.Branch -> {
                        val test = if (opcode == 0x0d) bits(s, a) else pureInteger(opcode, bits(s, a), bits(s, b))
                        next = if (test != 0L) 0 else 1
                    }
                    SsaOp.Table -> {
                        val selector = bits(s, a).toInt()
                        next = if (selector in edges[current].indices) selector else edges[current].lastIndex
                    }
                    SsaOp.Jump -> Unit
                    SsaOp.Return -> {
                        copy(frame, spills[dest])
                        return frame.leave(cost + costs[current])
                    }
                    SsaOp.Resume -> return leave(frame, cost, info)
                    else -> error("unsupported register operation $op")
                }
                pc += STRIDE
            }
            val edge = edges[current][next]
            if (edge.target <= current) {
                if (edge.target < 0 || !frame.backedge(cost + costs[current])) {
                    return leave(frame, cost, code[end - 1])
                }
                cost = 0
            } else if (!charged) cost += costs[current]
            copy(frame, edge.moves)
            current = edge.target
        }
    }
}

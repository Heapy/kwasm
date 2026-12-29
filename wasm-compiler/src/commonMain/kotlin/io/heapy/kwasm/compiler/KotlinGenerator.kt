package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompilationSpec
import io.heapy.kwasm.CompiledLayout
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.SsaBlock
import io.heapy.kwasm.ir.SsaEdge
import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue
import io.heapy.kwasm.ir.scalarFlow

@InternalKwasmApi
public class KotlinRegion internal constructor(
    public val layout: CompiledLayout,
    public val method: String,
    public val source: String,
    public val procedure: KotlinRegion? = null,
)

/** Use an identical callee and recovery protocol for a shared method and Kotlin inlining. */
@InternalKwasmApi
public enum class ProcedureMode { Dispatch, Shared, Inline, InlineOrShared }

@InternalKwasmApi
public class KotlinGenerator(
    override val passes: LoopPasses = LoopPasses(),
    canonicalizeNaNs: Boolean = false,
    private val promoteGlobals: Boolean = false,
    override val modulePasses: ModulePasses = ModulePasses.None,
    private val references: ManagedCalls? = null,
    private val procedures: ProcedureMode = ProcedureMode.Dispatch,
    private val inlineBudget: Int = 256,
    override val terminalExits: Boolean = false,
) : CodeGenerator<KotlinRegion> {
    init { require(inlineBudget in 0..256) }

    override val types: GeneratorTypes = if (references == null) GeneratorTypes.Integers else GeneratorTypes.Managed
    override val managedCalls: ManagedCalls get() = references ?: ManagedCalls.Dispatch
    override val spec: CompilationSpec = CompilationSpec(
        canonicalizeNaNs = canonicalizeNaNs,
        options = when (passes) {
            LoopPasses() -> "speed"
            LoopPasses.None -> "baseline"
            else -> "induction=${passes.induction},invariants=${passes.invariants},ranges=${passes.ranges}"
        } + (if (promoteGlobals) ",globals" else "") + modulePasses.options() +
            (references?.let { ",references=${it.name}" } ?: "") +
            (if (procedures != ProcedureMode.Dispatch) ",procedure=${procedures.name},inlineBudget=$inlineBudget" else "") +
            (if (terminalExits) ",terminal" else ""),
    )

    override fun emit(plan: RegionPlan): Compilation<KotlinRegion> {
        val layout = plan.layout
        if (layout.cost == 0) return Compilation.Declined(Refusal.UnsupportedBody)
        // Leave room for branches, frames and Kotlin compiler scaffolding in a JVM method.
        if (layout.exits.size > 256) return Compilation.Declined(Refusal.CodeSize)
        val method = "run${layout.function}_${layout.root}"
        val child = if (procedures == ProcedureMode.Dispatch) null else procedure(plan)
        val linked = if (child == null) layout else CompiledLayout(
            layout.function, layout.locals, layout.peak, layout.cost + child.layout.cost,
            layout.memory || child.layout.memory, layout.results, layout.entries, layout.exits, layout.managed, layout.path,
        )
        val source = KotlinEmitter(plan, promoteGlobals && child == null, child).render(method)
        // Charge even a shared helper against each individual admission. Never exceed
        // the code ceiling if a subset of this module is later emitted separately.
        val bytes = source.length + (child?.source?.length ?: 0)
        if (bytes > 64 * 1024) return Compilation.Declined(Refusal.CodeSize)
        return Compilation.Emitted(KotlinRegion(linked, method, source, child), bytes)
    }

    private fun procedure(parent: RegionPlan): KotlinRegion? {
        val flow = parent.flow
        val module = flow.module
        // One distinct, direct local edge. A child always dispatches before a second
        // call, even if the second function is itself eligible as another region.
        val target = flow.blocks.mapNotNull { block ->
            val call = block.instructions.lastOrNull() ?: return@mapNotNull null
            if (call.op == SsaOp.Call && call.opcode == 0x10 && call.immediate >= module.importedFunctionCount &&
                block.index !in parent.procedures.calls
            ) call.immediate.toInt() else null
        }.distinct().singleOrNull() ?: return null
        if (target == flow.functionIndex || parent.procedures.calls.values.any {
                it.flow.functionIndex == target
            }
        ) return null
        val child = module.scalarFlow(target) ?: return null
        if (child.cost !in 1..256 || child.blocks.size > 48 || child.locals.size + child.peak > 128 ||
            GeneratorTypes.Integers.unsupported(child) != null || child.blocks.any { block ->
                block.instructions.any { row -> row.op == SsaOp.Call &&
                    (row.opcode != 0x10 || row.immediate.toInt() == target || row.immediate.toInt() == flow.functionIndex) }
            }
        ) return null
        val plan = child.plan(parent.key.id, passes, ProcedurePlan(), null)
        if (plan.layout.exits.size > 96) return null
        val method = "call$target"
        val mode = when {
            procedures == ProcedureMode.Shared -> ProcedureMode.Shared
            child.cost <= inlineBudget -> ProcedureMode.Inline
            procedures == ProcedureMode.InlineOrShared -> ProcedureMode.Shared
            else -> return null
        }
        val source = KotlinEmitter(plan, false).render(method, mode)
        return KotlinRegion(plan.layout, method, source)
    }
}

private class KotlinEmitter(
    private val plan: RegionPlan, promoteGlobals: Boolean, private val child: KotlinRegion? = null,
) {
    private val flow = plan.flow
    private val locals = flow.locals.size
    private val globals = if (!promoteGlobals || flow.loops.isEmpty()) emptyMap() else buildMap<Long, ValType> {
        val called = plan.procedures.calls.values.map { it.flow.blocks.single() }
        for (block in flow.blocks + called) for (row in block.instructions) {
            when (row.op) {
                SsaOp.GlobalRead -> put(row.immediate, row.outputs.single().type)
                SsaOp.GlobalWrite -> put(row.immediate, row.inputs.single().type)
                else -> Unit
            }
        }
    }
    private val written = if (globals.isEmpty()) emptySet() else flow.blocks.flatMap { it.instructions }
        .filter { it.op == SsaOp.GlobalWrite }.map { it.immediate }.toSet()
    private val inlineExit = plan.entryBlocks.size == 1 && flow.blocks.size == 2 &&
        flow.blocks.last().successors.isEmpty() && flow.blocks.first().successors.count { it.target == 1 } == 1
    private val out = StringBuilder()
    private var indent = 0

    private fun line(text: String) {
        repeat(indent) { out.append("    ") }
        out.appendLine(text)
    }

    private inline fun scope(head: String, tail: String = "}", body: () -> Unit) {
        line("$head {")
        indent++
        body()
        indent--
        line(tail)
    }

    fun render(method: String, callee: ProcedureMode? = null): String {
        val declaration = when (callee) {
            null -> "private fun $method(f: CompiledFrame, entry: Int): Int"
            ProcedureMode.Inline -> "internal inline fun $method(f: CompiledFrame, s: LongArray, entry: Int): Int"
            else -> "internal fun $method(f: CompiledFrame, s: LongArray, entry: Int): Int"
        }
        scope(declaration) {
            if (globals.size > 1 && written.isNotEmpty()) {
                line("if (!f.independentGlobals) return CompiledCode.UNAVAILABLE")
            }
            // Calls, faults and suspension all leave through spill, so no binding is cached across a host call.
            for ((index, type) in globals) {
                val read = "f.global${if (type.wide) "I64" else "I32"}($index)"
                if (index in written) {
                    line("val initial$index = $read")
                    line("var g$index = initial$index")
                } else line("val g$index = $read")
            }
            if (callee == null) line("val s = f.slots")
            if (plan.layout.managed != null) line("val m = f.managed")
            val registers = linkedMapOf<String, Pair<Int, ValType>>()
            for ((i, type) in flow.locals.withIndex()) registers[register(i, type)] = i to type
            for (block in flow.blocks) {
                for (value in block.parameters) registers[value.ref] = value.slot to value.type
                for (op in block.instructions) {
                    for (value in op.outputs) registers[value.ref] = value.slot to value.type
                }
            }
            val live = plan.entryBlocks.flatMap { flow.blocks[it].parameters }.mapTo(mutableSetOf()) { it.ref }
            for ((name, value) in registers) {
                val (slot, type) = value
                if (type is RefType) {
                    val initial = if (name in live) "m.references[$slot]" else "null"
                    line("var $name: Value.Ref? = $initial")
                    continue
                }
                val initial = when {
                    name in live -> "s[$slot]" + if (type.wide) "" else ".toInt()"
                    type.wide -> "0L"
                    else -> "0"
                }
                line("var $name = $initial")
            }
            line("var cost = 0")
            if (flow.blocks.size == 1 || inlineExit) {
                emitBlock(flow.blocks.first())
            } else {
                if (plan.entryBlocks.size == 1) line("var block = 0")
                else scope("var block = when (entry)") {
                    for ((i, target) in plan.entryBlocks.withIndex()) line("$i -> $target")
                    line("else -> error(\"invalid compiled entry\")")
                }
                scope("dispatch@ while (true)") {
                    scope("when (block)") {
                        for (block in flow.blocks) scope("${block.index} ->") { emitBlock(block) }
                        line("else -> error(\"invalid compiled block\")")
                    }
                }
            }
        }
        return out.toString()
    }

    private fun emitBlock(block: SsaBlock) {
        val schedule = plan.loops[block.index]
        val induction = schedule?.induction
        if (induction != null) {
            val (initial, step, limit, comparison) = induction
            val stride = literal(step.toLong(), ValType.I32)
            line("val iterations = countedIterations(start = ${initial.ref}, limit = ${limit.ref}, step = $stride, comparison = $comparison)")
            line("var left = iterations")
            if (schedule.guarded.isNotEmpty()) {
                line("val covered = coversIterations(${initial.ref}, $stride, iterations, ${schedule.extent}L, f.byteSize)")
            }
        }
        val hoisted = mutableMapOf<SsaValue, String>()
        for (i in schedule?.hoisted.orEmpty()) {
            val op = block.instructions[i]
            line("val h$i = ${op.expression(hoisted)}")
            hoisted[op.outputs.single()] = "h$i"
        }
        if (block.successors.any { it.target == block.index }) {
            scope("do", "} while (true)") { body(block, schedule, hoisted) }
        } else body(block, schedule, hoisted)
    }

    private fun body(block: SsaBlock, schedule: LoopSchedule?, hoisted: Map<SsaValue, String>) {
        for ((i, row) in block.instructions.withIndex()) {
            val output = row.outputs.singleOrNull()
            val args = row.inputs
            fun leave() = leave(block, i, row)
            fun edge(index: Int) = edge(block, block.successors[index], i, row)
            when (row.op) {
                SsaOp.Reference -> {
                    val exit = plan.exit(block.index, i)
                    val receiver = args.firstOrNull()?.ref ?: "null"
                    val at = args.getOrNull(1)?.ref ?: "0"
                    scope("if (!m.read($exit, $receiver, $at))") { leave() }
                    readResult(checkNotNull(output))
                }
                SsaOp.Call -> {
                    val receiver = row.receiverIndex()
                    if (receiver >= 0 && plan.layout.managed?.calls != ManagedCalls.Dispatch) {
                        val exit = plan.exit(block.index, i)
                        val prefix = checkNotNull(row.recovery).size - args.size
                        val at = if (args.size == 3) args[1 - receiver].ref else "0"
                        val target = args.last().ref
                        line("val suffix = m.call($exit, cost + ${block.cost}, $prefix, $target, ${args[receiver].ref}, $at)")
                        scope("if (suffix < 0)") { leave() }
                        line("cost = suffix")
                        readResult(checkNotNull(output))
                    } else if (child != null && row.opcode == 0x10 && row.immediate.toInt() == child.layout.function) {
                        procedure(block, i, row, child)
                    } else if (block.index in plan.procedures.imports) {
                        line("val binding = f.constantI32Import(cost + ${block.cost}, ${row.immediate})")
                        scope("if (binding == null)") { leave() }
                        line("${checkNotNull(output).ref} = binding.v")
                        line("cost = 0")
                    } else {
                        val leaf = plan.procedures.calls[block.index] ?: return leave()
                        inline(block, row, leaf) { leave() }
                    }
                    return transfer(block, block.successors.single())
                }
                SsaOp.Resume -> return leave()
                SsaOp.Return -> {
                    spill(args, flow.kind == ControlKind.Loop)
                    line("return f.leave(cost + ${block.cost})")
                    return
                }
                SsaOp.Jump -> return edge(0)
                SsaOp.Branch -> {
                    val test = comparison(row.opcode, args.first().ref, args.getOrNull(1)?.ref.orEmpty())
                    val branch = if (schedule?.induction == null) test else "if (iterations > 0) --left > 0 else $test"
                    scope("if ($branch)") { edge(0) }
                    edge(1)
                    return
                }
                SsaOp.Table -> {
                    scope("when (${args.single().ref})") {
                        for (j in block.successors.indices) {
                            val label = if (j == block.successors.lastIndex) "else" else j.toString()
                            scope("$label ->") { edge(j) }
                        }
                    }
                    return
                }
                SsaOp.GlobalRead -> {
                    val value = checkNotNull(output)
                    val read = folded(value) ?: if (row.immediate in globals) "g${row.immediate}" else row.expression()
                    line("${value.ref} = $read")
                }
                SsaOp.GlobalWrite -> {
                    val value = args.single()
                    if (row.immediate in globals) line("g${row.immediate} = ${value.ref}")
                    else line("f.setGlobal${if (value.type.wide) "I64" else "I32"}(${row.immediate}, ${value.ref})")
                }
                SsaOp.Load, SsaOp.Store -> {
                    val base = args.first().ref
                    val offset = row.immediate
                    val address = if (offset == 0L) base else "$base + $offset"
                    if (i !in schedule?.redundant.orEmpty() && row !in plan.procedures.checked) {
                        val guard = if (i in schedule?.guarded.orEmpty()) "!covered && " else ""
                        scope("if ($guard$base.toUInt().toLong() + ${offset + row.accessWidth}L > f.byteSize)") { leave() }
                    }
                    if (row.op == SsaOp.Load) {
                        line("${checkNotNull(output).ref} = ${row.load(address)}")
                    } else {
                        val value = args.last()
                        val narrow = if (value.type.wide && row.accessWidth < 8) ".toInt()" else ""
                        line("f.store${row.accessWidth * 8}($address, ${value.ref}$narrow)")
                    }
                }
                else -> {
                    if (row.recovery != null) scope("if (${row.guard()})") { leave() }
                    val result = checkNotNull(output)
                    val expression = folded(result) ?: hoisted[result] ?: row.expression()
                    if (result.ref != expression) line("${result.ref} = $expression")
                }
            }
        }
        edge(block, block.successors.single(), -1, null)
    }

    private fun procedure(block: SsaBlock, i: Int, row: SsaInstruction, callee: KotlinRegion) {
        val stack = checkNotNull(row.recovery)
        val prefix = stack.size - row.inputs.size
        val layout = callee.layout
        val table = "GeneratedProcedures.layout${layout.function}"
        line("val child = f.enterProcedure(cost + ${block.cost}, $prefix, $table)")
        scope("if (child == null)") { leave(block, i, row) }
        for ((slot, arg) in row.inputs.withIndex()) {
            line("child[$slot] = ${arg.ref}" + if (arg.type.wide) "" else ".toLong()")
        }
        for (slot in row.inputs.size until layout.locals) line("child[$slot] = 0L")
        line("val exit = GeneratedProcedures.${callee.method}(f, child, 0)")
        line("f.finishProcedure($table, exit)")
        scope("if (exit != 0)") {
            // The call checkpoint and child suffix are paid. Publish the call inputs
            // without charging any of them again. The runtime rebuilds both frames.
            spill(stack, true)
            line("return ${plan.exit(block.index, i)}")
        }
        for ((slot, value) in row.outputs.withIndex()) {
            line("${value.ref} = child[${layout.locals + slot}]" + if (value.type.wide) "" else ".toInt()")
        }
        line("cost = 0")
    }

    private fun readResult(value: SsaValue) {
        val rhs = when {
            value.type is RefType -> "m.reference"
            value.type.wide -> "m.scalar"
            else -> "m.scalar.toInt()"
        }
        line("${value.ref} = $rhs")
    }

    private fun edge(block: SsaBlock, edge: SsaEdge, i: Int, row: SsaInstruction?) {
        if (edge.target < 0) return leave(block, i, checkNotNull(row))
        if (edge.backedge) {
            scope("if (!f.backedge(cost + ${block.cost}))") { leave(block, i, checkNotNull(row)) }
            line("cost = 0")
        } else if (block.cost != 0) line("cost += ${block.cost}")
        transfer(block, edge)
    }

    private fun transfer(block: SsaBlock, edge: SsaEdge) {
        val target = flow.blocks[edge.target]
        // A label transfer only drops intervening operands. Copy low to high after the poll.
        for ((p, value) in target.parameters.zip(edge.arguments)) {
            if (p.ref == value.ref) continue
            check(p.slot < value.slot)
            line("${p.ref} = ${value.ref}")
        }
        if (edge.target == block.index) line("continue")
        else if (inlineExit) emitBlock(target)
        else {
            line("block = ${edge.target}")
            line("continue@dispatch")
        }
    }

    private fun folded(value: SsaValue): String? =
        plan.procedures.values[value]?.let { literal(it, value.type) }

    private fun inline(block: SsaBlock, call: SsaInstruction, leaf: InlineLeaf, exit: () -> Unit) {
        val fn = leaf.flow
        val body = fn.blocks.single()
        val target = fn.functionIndex
        if (call.tableIndex != null) {
            scope("if (!f.matchesTable(${call.tableIndex}, ${call.inputs.last().ref}, $target))", body = exit)
        }
        for ((base, extent) in leaf.guards) {
            scope("if (${base.ref}.toUInt().toLong() + ${extent}L > f.byteSize)", body = exit)
        }
        val peak = checkNotNull(call.recovery).size - call.inputs.size + fn.peak
        scope("if (!f.enterLeaf(cost + ${block.cost}, $target, ${fn.locals.size}, $peak))", body = exit)
        line("cost = ${body.cost}")
        val names = mutableMapOf<SsaValue, String>()
        fun ref(value: SsaValue): String = if (value.name == 0) value.ref else names.getValue(value)
        for (parameter in body.parameters) {
            names[parameter] = leaf.constants[parameter]?.let { literal(it, parameter.type) }
                ?: if (parameter.slot < fn.signature.params.size) call.inputs[parameter.slot].ref
                else literal(0, parameter.type)
        }
        for ((i, op) in body.instructions.withIndex()) {
            if (op.op == SsaOp.Return) {
                if (op.inputs.isNotEmpty()) line("${call.outputs.single().ref} = ${ref(op.inputs.single())}")
                return
            }
            val result = op.outputs.single()
            val constant = leaf.constants[result]
            if (constant != null) {
                names[result] = literal(constant, result.type)
                continue
            }
            val expression = when {
                op.op == SsaOp.Load -> op.load("${ref(op.inputs.first())} + ${op.immediate}")
                op.op == SsaOp.GlobalRead && op.immediate in globals -> "g${op.immediate}"
                else -> op.expression(names)
            }
            val name = "t${block.index}_$i"
            names[result] = name
            line("val $name = $expression")
        }
    }

    private fun leave(block: SsaBlock, i: Int, row: SsaInstruction) {
        spill(checkNotNull(row.recovery), true)
        line("return f.leave(cost + ${row.costBefore}, ${plan.exit(block.index, i)})")
    }

    private fun spill(stack: List<SsaValue>, keepLocals: Boolean) {
        fun write(slot: Int, value: String, type: ValType) {
            if (type is RefType) line("m.references[$slot] = $value")
            else line("s[$slot] = $value" + if (type.wide) "" else ".toLong()")
        }
        for (index in written) {
            val suffix = if (globals.getValue(index).wide) "I64" else "I32"
            line("if (g$index != initial$index) f.setGlobal$suffix($index, g$index)")
        }
        if (keepLocals) for ((i, type) in flow.locals.withIndex()) write(i, register(i, type), type)
        for ((i, operand) in stack.withIndex()) write(locals + i, operand.ref, operand.type)
    }
}

package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.isValueSubtype

/** A parallel copy is confined to the taken edge. In particular br_if leaves its arguments on fallthrough. */
private class Edge(val source: Int, val next: Int, val transfer: ScalarTransfer) {
    fun read(slot: Int): Int = if (slot - transfer.destination in 0 until transfer.count) {
        transfer.source + (slot - transfer.destination)
    } else slot
}

private class Block(val start: Int, val end: Int) {
    var index = -1
    val incoming = mutableListOf<Edge>()
    val outgoing = mutableListOf<Edge>()
    lateinit var values: BlockValues
    var dominator = -1
}

/** Split before named labels and after all control transfers, including dispatch and side exits. */
private fun ScalarGraph.splitBlocks(): List<Block> {
    val leaders = BooleanArray(rows.size + 1)
    leaders[0] = true
    for ((i, row) in rows.withIndex()) {
        // Also works on the unfused graph, before SSA creates joins for these labels.
        row.target?.let { if (it.address >= 0) leaders[it.address] = true }
        if (row.opcode == ScalarOp.TABLE) for (choice in tables[row.right]) leaders[choice.address] = true
        if (row.target != null || row.opcode == ScalarOp.TABLE || row.opcode == ScalarOp.RETURN ||
            row.opcode == ScalarOp.END || row.opcode == ScalarOp.INVOKE || row.opcode == ScalarOp.RESUME
        ) leaders[i + 1] = true
    }
    val starts = leaders.indices.filter { leaders[it] }
    val all = starts.zipWithNext { a, b -> Block(a, b) }
    val byRow = IntArray(rows.size) { -1 }
    for ((i, block) in all.withIndex()) byRow[block.start] = i
    val pending = ArrayDeque<Block>()
    fun discover(block: Block) {
        if (block.index < 0) {
            block.index = 0
            pending += block
        }
    }
    discover(all.first())
    while (pending.isNotEmpty()) {
        val block = pending.removeFirst()
        val row = rows[block.end - 1]
        fun edge(address: Int) {
            if (address >= 0) discover(all[byRow[address]])
        }
        row.target?.let { edge(it.address) }
        if (row.opcode == ScalarOp.TABLE) for (choice in tables[row.right]) edge(choice.address)
        if (row.fallsThrough) edge(block.end)
    }
    // Omit dead synthetic rows after returns and table branches. Keep source order so
    // every non-backedge predecessor is already numbered when a block is visited.
    val blocks = all.filter { it.index >= 0 }
    for ((i, block) in blocks.withIndex()) block.index = i
    for (block in blocks) {
        val row = rows[block.end - 1]
        fun edge(address: Int, copy: Int = 0) {
            val next = if (address < 0) -1 else all[byRow[address]].index
            val edge = Edge(block.index, next, ScalarTransfer(copy))
            block.outgoing += edge
            if (next >= 0) blocks[next].incoming += edge
        }
        row.target?.let {
            edge(it.address, if (row.opcode == ScalarOp.JUMP || row.opcode == ScalarOp.IF_TRUE) row.destination else 0)
        }
        if (row.opcode == ScalarOp.TABLE) for (choice in tables[row.right]) {
            edge(choice.address, choice.transfer(locals, row.height - 1))
        }
        if (row.fallsThrough) edge(block.end)
    }
    return blocks
}

/**
 * Cut before the first call on a terminal path. Test the original CFG, including the
 * continuation of every call. Cutting first could hide a path back to the loop.
 */
internal fun ScalarGraph.terminalProjection(): ScalarGraph? {
    val blocks = splitBlocks()
    if (blocks.first().incoming.isEmpty()) return null
    val pending = ArrayDeque<Block>()
    val seen = BooleanArray(blocks.size)
    fun visit(index: Int) {
        if (index >= 0 && !seen[index]) {
            seen[index] = true
            pending += blocks[index]
        }
    }
    visit(0)
    while (pending.isNotEmpty()) {
        val block = pending.removeFirst()
        if (rows[block.end - 1].opcode == ScalarOp.INVOKE) return null
        for (incoming in block.incoming) visit(incoming.source)
    }
    if (rows.none { it.opcode == ScalarOp.INVOKE }) return this

    // A continuation can still be live via a different predecessor. Preserve its
    // stack height and all its labels even if it directly follows an unpaid call.
    seen.fill(false)
    visit(0)
    while (pending.isNotEmpty()) {
        val block = pending.removeFirst()
        if (rows[block.end - 1].opcode != ScalarOp.INVOKE) for (edge in block.outgoing) visit(edge.next)
    }
    val kept = mutableListOf<ScalarRow>()
    val choices = mutableListOf<List<ScalarLabel>>()
    val labels = mutableSetOf<ScalarLabel>()
    val addresses = IntArray(rows.size) { -1 }
    for (block in blocks) if (seen[block.index]) for (i in block.start until block.end) {
        val row = rows[i]
        addresses[i] = kept.size
        row.target?.let { if (it !== outer) labels.add(it) }
        if (row.opcode == ScalarOp.TABLE) {
            val table = tables[row.right]
            row.right = choices.size
            choices += table
            labels.addAll(table)
        }
        kept += if (row.opcode == ScalarOp.INVOKE) {
            ScalarRow(row.scope, row.pc, row.height, ScalarOp.RESUME, 0, 0, 0, null, 0)
        } else row
    }
    if (addresses.last() < 0) kept += rows.last()
    for (label in labels) label.address = addresses[label.address].also { check(it >= 0) }
    return ScalarGraph(kept, choices, choices.sumOf { it.size }, outer, root, locals, retained, peak,
        instructions, usesMemory, recursive, domain, hasLoop)
}

private val ScalarRow.fallsThrough: Boolean get() = when (opcode) {
    ScalarOp.JUMP, ScalarOp.TABLE, ScalarOp.RETURN, ScalarOp.END, ScalarOp.RESUME -> false
    else -> true
}

/** Wasm branches only go backwards to enclosing loop headers. Removing those edges gives a DAG. */
private fun List<Block>.findDominators() {
    for (block in this) {
        if (block.index == 0) continue
        var common = -1
        for (incoming in block.incoming) {
            var next = incoming.source
            if (next >= block.index) continue
            if (common < 0) common = next
            while (next != common) {
                if (next > common) next = this[next].dominator else common = this[common].dominator
            }
        }
        check(common >= 0) { "no dominating entry for block ${block.index}" }
        block.dominator = common
    }
}

private fun naturalLoops(blocks: List<SsaBlock>): List<NaturalLoop> = buildList {
    for (header in blocks) {
        val latches = header.predecessors.filter { it >= header.index }
        if (latches.isEmpty()) continue
        val members = mutableSetOf(header.index)
        val work = ArrayDeque(latches)
        while (work.isNotEmpty()) {
            val id = work.removeLast()
            if (!members.add(id)) continue
            check(id > header.index) { "loop has an outside entry from block $id" }
            work.addAll(blocks[id].predecessors)
        }
        val exits = members.flatMap { blocks[it].successors }.filter { it.target !in members }
        add(NaturalLoop(header.index, latches, members, exits))
    }
}

/** Propagate demanded block parameters, not whole frames. Only exits require all local definitions. */
private fun List<Block>.solveLiveness() {
    val work = ArrayDeque(asReversed())
    val queued = BooleanArray(size) { true }
    while (work.isNotEmpty()) {
        val block = work.removeFirst()
        queued[block.index] = false
        for (edge in block.incoming) {
            val from = this[edge.source].values
            var changed = false
            for (p in block.values.inputs) if (block.values.live[p.slot]) {
                val value = from.output(edge.read(p.slot), p.type)
                if (from.demand(value)) changed = true
            }
            if (changed && !queued[edge.source]) {
                work.addLast(this[edge.source])
                queued[edge.source] = true
            }
        }
    }
}

internal fun ScalarGraph.controlFlow(module: Module, functionIndex: Int): ScalarFlow? {
    val fn = module.functions[functionIndex - module.importedFunctionCount]
    val localTypes = module.functionType(functionIndex).params + fn.locals
    val blocks = splitBlocks()
    blocks.findDominators()
    val stacks = arrayOfNulls<List<ValType>>(rows.size)
    // A branch to the function label reaches the synthetic return even when
    // the validator marks the source fallthrough after an unconditional jump dead.
    stacks[rows.lastIndex] = root.signature.results
    val sites = rows.map { sourcePosition(functionIndex, it.scope.body, it.pc) }
    module.visitStackMaps(sites) { i, state ->
        if (!state.reachable) return@visitStackMaps
        val row = rows[i]
        val base = state.controls.last().height - row.scope.base
        check(base >= 0 && base + row.height == state.operands.size) {
            "invalid stack at function $functionIndex row $i"
        }
        stacks[i] = List(row.height) { checkNotNull(state.operands[base + it]) }
    }
    // Standalone loop analysis may be requested for a lexically present but unreachable body.
    if (stacks[0] == null) return null
    for (block in blocks) {
        val values = BlockValues(module, block.index, localTypes, checkNotNull(stacks[block.start]), constants, peak)
        block.values = values
        for (i in block.start until block.end) {
            val row = rows[i]
            val backedge = i == block.end - 1 && block.outgoing.any { it.next <= block.index }
            val stack = checkNotNull(stacks[i]) { "unreachable row $i in function $functionIndex" }
            if (!row.omitted) values.append(i, row, stack, stacks.getOrNull(i + 1), backedge, root)
            values.cost += row.cost
        }
        verifyLabels(module, block, blocks, stacks)
    }
    blocks.solveLiveness()
    val result = blocks.map { block ->
        val v = block.values
        val successors = block.outgoing.map { edge ->
            val args = if (edge.next < 0) emptyList() else blocks[edge.next].values.parameters.map {
                v.output(edge.read(it.slot), it.type)
            }
            SsaEdge(block.index, edge.next, args)
        }
        SsaBlock(
            block.index, rows[block.start].position(), v.stack, v.parameters, v.instructions, v.cost,
            block.incoming.map { it.source }.distinct(), successors, block.dominator,
        )
    }
    return ScalarFlow(module, functionIndex, root.kind, root.signature, localTypes, peak, instructions, usesMemory,
        result, naturalLoops(result))
}

/** Check the complete logical label tuple even if the successor discards some arguments. */
private fun ScalarGraph.verifyLabels(module: Module, block: Block, blocks: List<Block>, stacks: Array<List<ValType>?>) {
    val row = rows[block.end - 1]
    if (row.cost == 0) return
    val last = row.scope.body[row.pc + row.cost - 1]
    if (last !is Instr.Br && last !is Instr.BrIf && last !is Instr.BrTable && last !== Instr.Return) return
    val stack = checkNotNull(stacks[block.end - 1])
    val top = when {
        last is Instr.BrTable -> row.height - 1
        last !is Instr.BrIf -> row.height
        row.operation and ScalarOp.BRANCH != 0 -> row.destination - locals
        row.scope.body[row.pc] is Instr.LocalGet -> row.height
        else -> row.height - 1
    }
    val labels = if (row.opcode == ScalarOp.TABLE) tables[row.right] else listOfNotNull(row.target)
    for ((index, label) in labels.withIndex()) {
        val edge = block.outgoing[index]
        if (label === outer) {
            check(edge.next == -1)
            continue
        }
        val expected = checkNotNull(stacks[blocks[edge.next].start]) {
            "missing label stack from ${row.position()} to ${rows[blocks[edge.next].start].position()}"
        }
        check(expected.size == label.base + label.arity && top >= expected.size)
        check(edge.transfer.bits == label.transfer(locals, top))
        for (i in expected.indices) {
            check(module.isValueSubtype(stack[edge.read(locals + i) - locals], expected[i])) { "wrong label type at ${row.position()}" }
        }
    }
}

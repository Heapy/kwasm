package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.scalarAccess

private const val MIN_STRAIGHT_LINE_LENGTH = 16

/** Backends own their graph after the common value numbering and liveness passes. */
internal fun Module.planRegisterBody(
    functionIndex: Int,
    body: List<Instr>,
    kind: ControlKind,
    code: ExecutableBody?,
    foldExtraction: Boolean,
    loopType: BlockType = BlockType.Empty,
    accumulator: Boolean = false,
    superinstructions: Boolean = false,
    canonicalizeNaNs: Boolean = false,
    vectorFusion: Boolean = true,
    vectorCompiler: VectorCompiler? = null,
    loopCompiler: VectorLoopCompiler? = null,
    terminalExits: Boolean = false,
): RegisterPlan? {
    // Keep the register VM's compilation threshold out of the common IR. Short numeric
    // helpers can still repay lowering when they contain a chain or a guarded return.
    val short = kind == ControlKind.Function && body.size < MIN_STRAIGHT_LINE_LENGTH
    val smallHelper = short && !body.hasMultiplePureOperators()
    if (smallHelper && body.none { it.mayJustifyShortPlan() }) return null
    val graph = lowerScalarBody(functionIndex, body, kind, code, foldExtraction, loopType,
        terminalExits = terminalExits) ?: return null
    if (canonicalizeNaNs && graph.domain.floating) return null
    if (smallHelper && !graph.domain.vectors && graph.instructions < MIN_STRAIGHT_LINE_LENGTH && !graph.hasLoop && !graph.recursive &&
        graph.rows.none { it.opcode == ScalarOp.RESUME }
    ) return null
    val kernels = if ((vectorCompiler != null || loopCompiler != null) && graph.domain.vectors && graph.usesMemory) {
        graph.scheduleVectorKernels(vectorCompiler, loopCompiler.takeIf { importedMemoryCount + memories.size == 1 })
    } else null
    if (!graph.recursive) graph.joinArithmetic()
    if (accumulator || superinstructions) graph.scheduleChains(accumulator, superinstructions)
    if (superinstructions && vectorFusion && graph.domain.vectors && graph.usesMemory) graph.scheduleVectorLoads()
    graph.compact()
    if (graph.mixed) graph.recordOperandTypes(this, functionIndex)
    val globals = graph.allocateGlobals() ?: return null
    val direct = !graph.domain.vectors && !graph.hasLoop && !graph.recursive && !graph.usesMemory &&
        globals.none { RegisterGlobal(it).written }
    return graph.encode(direct, globals, canonicalizeNaNs, kernels)
}

private val NO_GLOBALS = IntArray(0)

/**
 * No guest code outside this plan runs between entry and publication. Keep the
 * globals in separate slots during this interval and use ordinary moves inside
 * the loop. Self-calls would need to share these slots across scratch frames.
 */
private fun ScalarGraph.allocateGlobals(): IntArray? {
    if (rows.none { it.opcode == ScalarOp.GLOBAL_GET || it.opcode == ScalarOp.GLOBAL_SET }) return NO_GLOBALS
    if (recursive) return null
    val start = locals + peak + constants.size
    val indices = IntArray(minOf(rows.size, MAX_REGISTERS - start))
    var size = 0
    for (row in rows) {
        if (row.opcode != ScalarOp.GLOBAL_GET && row.opcode != ScalarOp.GLOBAL_SET) continue
        val index = row.left
        var position = 0
        while (position < size && RegisterGlobal(indices[position]).index != index) position++
        if (position == size) {
            if (size == indices.size) return null
            indices[size++] = index
        }
        val slot = start + position
        if (row.opcode == ScalarOp.GLOBAL_SET) {
            indices[position] = RegisterGlobal(index, written = true).bits
            row.left = row.destination
            row.destination = slot
        } else row.left = slot
        row.operation = ScalarOp.MOVE
        row.right = 0
    }
    return indices.copyOf(size)
}

private fun Instr.mayJustifyShortPlan(): Boolean =
    this is Instr.Block || this is Instr.Loop || this is Instr.If || this is Instr.Simd || this is Instr.Call && !tail

private fun List<Instr>.hasMultiplePureOperators(): Boolean {
    var first = false
    for (op in this) {
        if (op !is Instr.Numeric || op.mayTrap) continue
        if (first) return true
        first = true
    }
    return false
}

/** Relocate both ordinary labels and table targets before discarding the original row numbers. */
private fun ScalarGraph.compact() {
    val addresses = IntArray(rows.size)
    // Backedges always skip the entry-only constant definitions, even at loop PC zero.
    var size = constants.size
    for ((i, row) in rows.withIndex()) {
        addresses[i] = size
        if (!row.omitted) size++
    }
    fun relocate(label: ScalarLabel) {
        if (label === outer) return
        label.offset = rows[label.address].offset
        label.row = addresses[label.address]
    }
    for (row in rows) row.target?.let { relocate(it) }
    for (table in tables) for (choice in table) relocate(choice)
    rows.removeAll { it.omitted }
    if (constants.isNotEmpty()) rows.addAll(0, constants)
}

/** Allocate only the words that survive SSA lowering. All costs remain in source units. */
private fun ScalarGraph.encode(
    directCall: Boolean, globals: IntArray, canonicalizeNaNs: Boolean, kernels: Array<VectorBinding>?,
): RegisterPlan {
    val exits = rows.count { it.target === outer }
    // Put side exits after the normal end. The fast path keeps ordinary
    // branches, and only a taken exit restores the original instruction.
    var choicesAt = (rows.size + exits) * RegisterOp.WIDTH
    val transfers = rows.sumOf {
        if (it.opcode == ScalarOp.TABLE && it.operation and ScalarOp.TRANSFER != 0) tables[it.right].size else 0
    }
    var recoveryAt = choicesAt + targets + transfers
    val code = IntArray(recoveryAt + globals.size + rows.sumOf { ((it.recovery?.size ?: 0) + 3) / 4 })
    var nextExit = rows.size
    // Each temporary register has a defining row. Calls additionally need consecutive
    // argument registers even if the argument is computed only on an exit.
    var stride = maxOf(1, locals + root.parameters)
    var accumulatorTransfers = 0
    var superinstructions = 0
    for ((i, row) in rows.withIndex()) {
        val pos = i * RegisterOp.WIDTH
        val after = row.after
        val op = row.opcode
        if (op == ScalarOp.RESUME) {
            code[pos] = ScalarOp.END
            code[pos + 1] = i + 1
            continue
        }
        if (op == RegisterOp.VECTOR_KERNEL) {
            // The payload is a binding index. It can alias the accumulator sentinel numerically.
            superinstructions++
            code[pos] = op or (row.destination shl RegisterOp.PAYLOAD_SHIFT)
            code[pos + 1] = row.left
            code[pos + 2] = row.right
            continue
        }
        if (op in RegisterOp.PAIR_I32..RegisterOp.LOAD_TREE || op == RegisterOp.LOAD_VECTOR) superinstructions++
        if (row.target == null && row.destination == RegisterOp.ACC) {
            accumulatorTransfers++
        } else if (row.target == null) {
            val required = when (op) {
                ScalarOp.CALL -> row.destination + maxOf(root.signature.params.size, 1)
                ScalarOp.RETURN, ScalarOp.END, ScalarOp.TABLE, ScalarOp.STORE -> 0
                else -> row.destination + 1
            }
            stride = maxOf(stride, required)
        }
        if (op == ScalarOp.SIMD || op == ScalarOp.SIMD_MEMORY) {
            val ins = row.simd
            val sub = ins.operation.subOpcode
            val handler = when (sub) {
                0 -> RegisterOp.V128_LOAD
                11 -> RegisterOp.V128_STORE
                else -> op
            }
            code[pos] = handler or (row.destination shl RegisterOp.PAYLOAD_SHIFT)
            code[pos + 1] = row.left or (row.right shl 8) or (row.third shl 16)
            code[pos + 2] = if (ins is Instr.Simd.Memory) ins.offset.toInt() else sub
            continue
        }
        val flags = row.operation
        val branch = op == RegisterOp.STEP || op == RegisterOp.COPY_BACK || row.operation and ScalarOp.BRANCH != 0
        val target = if (row.target === outer) {
            val exit = nextExit++
            code[exit * RegisterOp.WIDTH] = ScalarOp.END
            code[exit * RegisterOp.WIDTH + 1] = i + 1
            exit
        } else row.target?.row
        if (op == ScalarOp.TABLE) {
            val choices = tables[row.right]
            code[pos] = flags or (choices.lastIndex shl RegisterOp.PAYLOAD_SHIFT)
            code[pos + 1] = row.left
            code[pos + 2] = choicesAt
            for (choice in choices) {
                code[choicesAt++] = RegisterTarget(choice.row, branchAdjustment(i, choice)).bits
            }
            if (row.operation and ScalarOp.TRANSFER != 0) {
                for (choice in choices) code[choicesAt++] = choice.transfer(locals, row.height - 1)
            }
            continue
        }
        // Only a taken forward branch can return directly. Keep the
        // original target for other incoming edges.
        if (recursive && branch && target != null && target > i && target < rows.size) {
            val end = rows[target]
            if (end.operation and 255 == ScalarOp.RETURN && end.destination == 0) {
                val count = after + end.after - checkNotNull(row.target).offset
                val condition = flags and (ScalarOp.BRANCH or ScalarOp.IMMEDIATE)
                code[pos] = ScalarOp.RETURN or condition or (count shl RegisterOp.PAYLOAD_SHIFT)
                code[pos + 1] = (end.left shl 16) or (op shl 8) or row.left
                code[pos + 2] = row.right
                continue
            }
        }
        val payload = when {
            row.target === outer -> 0
            row.target != null -> branchAdjustment(i, row.target)
            op == ScalarOp.RETURN || op == ScalarOp.END -> after
            else -> row.destination
        }
        code[pos] = flags or (payload shl RegisterOp.PAYLOAD_SHIFT)
        code[pos + 1] = when {
            branch -> (checkNotNull(target) shl 8) or row.left
            target != null -> (row.destination shl 8) or (row.left and 255)
            op == ScalarOp.RETURN -> (row.destination shl 8) or row.left
            op == ScalarOp.LOAD || op == ScalarOp.STORE || op in RegisterOp.PAIR_LOAD..RegisterOp.LOAD_WIDE ->
                (checkNotNull(scalarAccess(row.left and 255)).width shl 16) or row.left
            else -> row.left
        }
        code[pos + 2] = if (target != null && !branch) target else row.right
    }
    val sites = RegisterSites(LongArray(rows.size))
    val scopes = Array(rows.size) { i ->
        val row = rows[i]
        // A jump enters a fused call before computing its argument. Only
        // the actual call can exit, with that argument already available.
        val resumeOffset = if (row.operation and 255 == ScalarOp.CALL) {
            row.after - 1
        } else row.offset
        val recovery = row.recovery
        val start = if (recovery == null) -1 else recoveryAt
        if (recovery != null) {
            for (j in recovery.indices step 4) code[recoveryAt++] = recovery.pack(j)
        }
        sites[i] = RegisterSite(row.pc, row.height, resumeOffset, start, row.after)
        row.scope
    }
    if (globals.isNotEmpty()) {
        check(code.size == recoveryAt + globals.size)
        globals.copyInto(code, recoveryAt)
        stride = locals + peak + constants.size + globals.size
    }
    return RegisterPlan(
        code, sites, scopes, root.signature, locals, retained, stride, peak, instructions, usesMemory, recursive, mixed,
        domain.vectors, canonicalizeNaNs, directCall, accumulatorTransfers, superinstructions, globals.size, kernels,
    )
}

private fun ByteArray.pack(start: Int): Int {
    var word = 0
    for (i in start until minOf(start + 4, size)) word = word or (this[i].toInt() shl ((i - start) * 8))
    return word
}

// A backedge starts a new checkpoint interval. Forward edges keep the current one.
private fun ScalarGraph.branchAdjustment(from: Int, to: ScalarLabel): Int =
    (if (to.row <= from) 0 else rows[from].after) - to.offset

/** Only combine single-entry rows. A backedge can exit after the update at the original branch PC. */
private fun ScalarGraph.joinArithmetic() {
    var previous: ScalarRow? = null
    for ((index, row) in rows.withIndex()) {
        if (row.entry != null) previous = null
        if (row.omitted) continue
        val first = previous
        previous = null
        if (row.target != null) {
            if (first != null && row.target !== outer && row.target.address < index &&
                first.destination < locals && first.destination == first.left &&
                first.operation and ScalarOp.IMMEDIATE != 0 && first.opcode in 0x6a..0x6b &&
                (row.opcode == ScalarOp.JUMP || row.opcode in ScalarOp.IF_TRUE..ScalarOp.IF_FALSE && row.left == first.left) &&
                row.operation and ScalarOp.TRANSFER == 0
            ) {
                row.operation = RegisterOp.STEP or when (row.opcode) {
                    ScalarOp.IF_TRUE -> RegisterOp.WHEN_NONZERO
                    ScalarOp.IF_FALSE -> RegisterOp.WHEN_ZERO
                    else -> 0
                }
                row.left = first.left
                row.right = if (first.opcode == 0x6a) first.right else -first.right
                first.omitted = true
            }
            continue
        }
        if (row.opcode.i32Arity() != 2) continue
        if (first != null && first.destination >= locals && first.scope === row.scope) {
            if (combine(first, row) || combineRotations(first, row, index + 1)) {
                row.omitted = true
                continue
            }
        }
        previous = row
    }
}

/** Normalize both independent constant rotations to five-bit left distances. */
private fun ScalarGraph.combineRotations(first: ScalarRow, second: ScalarRow, next: Int): Boolean {
    if (first.opcode !in 0x77..0x78 || second.opcode !in 0x77..0x78 ||
        first.operation and ScalarOp.IMMEDIATE == 0 || second.operation and ScalarOp.IMMEDIATE == 0 ||
        second.destination < locals || second.left == first.destination || first.destination == second.destination
    ) return false
    val consumer = rows.getOrNull(next) ?: return false
    if (consumer.entry != null || consumer.omitted || consumer.scope !== first.scope ||
        consumer.operation != consumer.opcode || consumer.opcode.i32Arity() != 2 ||
        consumer.left != first.destination || consumer.right != second.destination
    ) return false
    fun distance(row: ScalarRow) = (if (row.opcode == 0x77) row.right else -row.right) and 31
    first.right = distance(first) or (distance(second) shl 5)
    first.left = (consumer.opcode shl 16) or (second.left shl 8) or first.left
    first.operation = RegisterOp.ROTATE_PAIR
    first.destination = consumer.destination
    consumer.omitted = true
    return true
}

private fun combine(first: ScalarRow, second: ScalarRow): Boolean {
    val inner = first.opcode
    val outer = second.opcode
    val operands = if (first.operation and ScalarOp.IMMEDIATE != 0) {
        if (second.operation and ScalarOp.IMMEDIATE != 0 ||
            second.right != first.destination || second.left == first.destination
        ) return false
        (first.left shl 8) or second.left
    } else {
        // For associative operations (a op b) op constant == a op (b op constant).
        if (second.operation and ScalarOp.IMMEDIATE == 0 || second.left != first.destination ||
            inner != outer || !inner.isAssociativeI32()
        ) return false
        val right = first.right
        first.right = second.right
        (right shl 8) or first.left
    }
    first.operation = outer or ScalarOp.IMMEDIATE
    first.destination = second.destination
    first.left = (inner shl 16) or operands
    return true
}

private fun Int.isAssociativeI32(): Boolean = this == 0x6a || this == 0x6c || this in 0x71..0x73

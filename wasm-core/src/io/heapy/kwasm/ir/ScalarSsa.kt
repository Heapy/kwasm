package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator

// Limit entry work and the linear search for an existing pair of literal words.
private const val MAX_ENTRY_CONSTANTS = 8

internal fun ScalarGraph.buildSsa() {
    markEntries()
    lowerValues()
    removeDeadWrites()
}

/** Fix source offsets before deleting copies. Jumps to eliminated reads still pay for them. */
private fun ScalarGraph.markEntries() {
    val stride = locals + peak
    val lastWrites = IntArray(locals) { -1 }
    fun mark(label: ScalarLabel, from: Int) {
        if (label === outer) return
        val target = rows[label.address]
        if (target.entry == null) {
            val arguments = if (target.opcode == ScalarOp.CALL && target.left != 0) 1 else 0
            target.entry = ScalarJoin(-1 - (label.address + 1) * stride, locals + target.height - arguments)
        }
        if (label.address <= from) {
            checkNotNull(target.entry).backedge(label.address, from, lastWrites, locals + label.base)
        }
    }
    var offset = 0
    for ((i, row) in rows.withIndex()) {
        row.offset = offset
        offset = if (row.opcode == ScalarOp.CALL) 0 else row.after
        if (row.target == null && row.destination < locals) {
            when (row.opcode) {
                ScalarOp.SKIP, ScalarOp.TABLE, ScalarOp.RETURN, ScalarOp.END, ScalarOp.RESUME -> Unit
                else -> lastWrites[row.destination] = i
            }
        }
        row.target?.let { mark(it, i) }
        if (row.opcode == ScalarOp.TABLE) for (choice in tables[row.right]) mark(choice, i)
    }
}

private fun ScalarGraph.lowerValues() {
    val ssa = ScalarSsa(locals, locals + peak, mixed, root, constants)
    var fallthrough = true
    var loopEnd = -1
    for ((index, row) in rows.withIndex()) {
        val entry = row.entry
        if (entry != null) {
            loopEnd = maxOf(loopEnd, entry.lastBackedge)
            if (fallthrough) entry.merge(ssa.values, ScalarTransfer(0))
            entry.enter(ssa.values)
        }
        val live = when (row.opcode) {
            ScalarOp.JUMP, ScalarOp.CALL -> row.height
            ScalarOp.IF_TRUE, ScalarOp.IF_FALSE -> if (row.left >= locals) row.height - 1 else row.height
            ScalarOp.TABLE -> row.height - 1
            ScalarOp.RETURN, ScalarOp.RESUME -> 0
            else -> if (row.target != null) row.destination - locals else -1
        }
        if (row.target === outer || row.target != null && row.target.address <= index ||
            row.opcode == ScalarOp.TABLE && tables[row.right].any { it.address <= index }
        ) ssa.snapshot(row)
        ssa.lower(rows, index)
        if (!recursive && index < loopEnd && row.opcode == ScalarOp.CONST && row.destination >= locals) {
            ssa.rememberConstant(row)
        }
        val next = rows.getOrNull(index + 1) ?: break
        if (live >= 0) ssa.finish(live)
        else if (next.entry != null) ssa.finish(next.height)
        if (row.opcode == ScalarOp.TABLE) {
            for (choice in tables[row.right]) {
                if (choice.address <= index) continue
                val transfer = choice.transfer(locals, row.height - 1)
                checkNotNull(rows[choice.address].entry).merge(ssa.values, ScalarTransfer(transfer))
            }
        } else if (row.target != null && row.target.address > index) {
            val transfer = if (row.opcode == ScalarOp.JUMP || row.opcode == ScalarOp.IF_TRUE) row.destination else 0
            checkNotNull(rows[row.target.address].entry).merge(ssa.values, ScalarTransfer(transfer))
        }
        fallthrough = when (row.opcode) {
            ScalarOp.RETURN, ScalarOp.RESUME, ScalarOp.TABLE, ScalarOp.JUMP -> false
            else -> true
        }
    }
}

/**
 * Walk physical registers backwards after alias recovery is fixed. Merge the live
 * locals of forward successors. Keep the entire frame at backedges, tables, calls
 * and possible faults. A function publishes only its results, while an isolated
 * loop must write all locals back to its caller.
 */
private fun ScalarGraph.removeDeadWrites() {
    val live = BooleanArray(locals + peak + constants.size)
    // Arithmetic and loads consume their stack operands. A later exit may conservatively
    // mark the same position live for a different definition, e.g. a tee alias on a backedge.
    // Locals and entry constants can have several uses without another physical write.
    fun consumed(slot: Int): Boolean = slot in locals until locals + peak || !live[slot]
    for (i in rows.indices.reversed()) {
        val row = rows[i]
        val op = row.opcode
        val dest = row.destination
        when {
            row.omitted -> Unit
            row.target != null && row.target.address > i -> {
                // A forward edge cannot publish a frame. Drop locals dead on both paths,
                // but keep the stack prefix, including the sources of label transfers.
                if (op == ScalarOp.JUMP) live.fill(false, 0, locals)
                checkNotNull(rows[row.target.address].entry).addLiveLocals(live, locals)
                val predicate = row.operation and ScalarOp.BRANCH != 0
                val top = if (predicate) dest else locals + row.height
                live.fill(true, locals, top)
                live.fill(false, top)
                if (op != ScalarOp.JUMP) live[row.left] = true
                if (predicate && row.operation and ScalarOp.IMMEDIATE == 0) live[row.right] = true
            }
            row.target != null || op == ScalarOp.TABLE || op == ScalarOp.CALL || op == ScalarOp.INVOKE || op == ScalarOp.RESUME ||
                op == ScalarOp.LOAD || op == ScalarOp.STORE || op == ScalarOp.CHECKED || op == ScalarOp.REFERENCE -> {
                if (op == ScalarOp.LOAD) {
                    val address = row.left ushr 8
                    if (address == dest || consumed(address)) row.lastReads = 1
                }
                val top = locals + row.height
                live.fill(true, 0, top)
                live.fill(false, top)
            }
            op == ScalarOp.SIMD_MEMORY || op == ScalarOp.SIMD -> {
                // Memory operations can trap even when the value is dead. Keep the
                // complete pre-operation state available for replay at this PC.
                if (op == ScalarOp.SIMD && !live[dest]) {
                    row.omitted = true
                } else {
                    if (row.simd.operation.result != null) live[dest] = false
                    val arity = row.simdArity
                    if (arity > 2) {
                        if (consumed(row.third)) row.lastReads = 4
                        live[row.third] = true
                    }
                    if (arity > 1) {
                        if (consumed(row.right)) row.lastReads = row.lastReads or 2
                        live[row.right] = true
                    }
                    if (arity > 0) {
                        if (consumed(row.left)) row.lastReads = row.lastReads or 1
                        live[row.left] = true
                    }
                    if (op == ScalarOp.SIMD_MEMORY) {
                        // A fault can recover a prefix from locals while a successful
                        // continuation still needs its materialized stack copies.
                        val map = checkNotNull(row.recovery)
                        live.fill(true, 0, locals)
                        live.fill(false, locals + row.height)
                        for (slot in 0 until row.height) live[map[slot].toInt() and 255] = true
                    }
                }
            }
            op == ScalarOp.END -> {
                live.fill(false)
                if (row.scope.kind == ControlKind.Loop) live.fill(true, 0, locals + row.height)
                else live.fill(true, locals, locals + row.height)
            }
            op == ScalarOp.RETURN -> {
                live.fill(false)
                live[row.left] = true
                if (dest != 0 && row.operation and ScalarOp.IMMEDIATE == 0) live[row.right] = true
            }
            op == ScalarOp.GLOBAL_SET -> live[dest] = true
            !live[dest] -> row.omitted = true
            op == ScalarOp.CONST || op == ScalarOp.GLOBAL_GET -> live[dest] = false
            else -> {
                live[dest] = false
                val left = row.left and 255
                if (consumed(left)) row.lastReads = 1
                live[left] = true
                when (op) {
                    ScalarOp.MOVE, ScalarOp.UNARY, ScalarOp.EXTRACT, ScalarOp.MATCH -> Unit
                    ScalarOp.SELECT -> {
                        live[row.left ushr 8] = true
                        live[row.right] = true
                    }
                    else -> if (row.operation and ScalarOp.IMMEDIATE == 0) {
                        if (consumed(row.right)) row.lastReads = row.lastReads or 2
                        live[row.right] = true
                    }
                }
            }
        }
        row.entry?.pruneLocals(live, locals)
    }
}

/**
 * Positive names identify defining rows. Negative names identify block arguments.
 * Locals stay in fixed registers. A stack name can share a local's register until
 * that local is overwritten. Only unresolved copies and joins need extra storage.
 */
private class ScalarSsa(
    private val locals: Int,
    stride: Int,
    private val mixed: Boolean,
    private val root: ScalarScope,
    private val constants: MutableList<ScalarRow>,
) {
    val values = IntArray(stride) { -1 - it }
    private val copies = arrayOfNulls<ScalarRow>(stride)
    private var expressions: ScalarExpressions? = null

    fun finish(height: Int) {
        for (i in 0 until height) materialize(locals + i)
        copies.fill(null, locals)
    }

    private fun materialize(slot: Int) {
        copies[slot]?.let { it.omitted = false }
        copies[slot] = null
    }

    // A previous read can use its local until that local gets a different SSA value.
    // If both versions are live, retain the original copy at its definition.
    private fun register(slot: Int): Int {
        val copy = copies[slot] ?: return slot
        if (copy.opcode == ScalarOp.CONST) return constantRegister(copy)
        if (values[copy.left] == values[slot]) return copy.left
        materialize(slot)
        return slot
    }

    fun rememberConstant(row: ScalarRow) {
        copies[row.destination] = row
    }

    // Wait for a register use. Folding and immediate operands need no preloaded value.
    // Fixed slots above the guest peak are immutable, so exit maps may alias them too.
    private fun constantRegister(row: ScalarRow): Int {
        for (constant in constants) {
            if (constant.left == row.left && constant.right == row.right) {
                row.omitted = true
                return constant.destination
            }
        }
        val slot = values.size + constants.size
        if (slot >= MAX_REGISTERS || constants.size >= MAX_ENTRY_CONSTANTS) return row.destination
        constants += ScalarRow(root, 0, root.parameters, ScalarOp.CONST, slot, row.left, row.right, null, 0)
        row.omitted = true
        return slot
    }

    private fun bind(slot: Int, value: Int) {
        copies[slot] = null
        values[slot] = value
    }

    fun snapshot(row: ScalarRow) {
        if (mixed && row.height > 0) row.recovery = layout(row.height)
        for (i in 0 until row.height) {
            val slot = locals + i
            val reg = register(slot)
            if (reg == slot) continue
            val map = row.recovery ?: layout(row.height).also { row.recovery = it }
            map[i] = reg.toByte()
        }
    }

    // In a mixed plan the second half receives the validated operand tags before encoding.
    private fun layout(height: Int): ByteArray =
        ByteArray(if (mixed) height * 2 else height) { if (it < height) (locals + it).toByte() else 0 }

    fun lower(rows: List<ScalarRow>, index: Int) {
        val row = rows[index]
        val dest = row.destination
        val result = index + 1
        when (row.opcode) {
            ScalarOp.MOVE -> {
                val value = values[row.left]
                if (row.entry == null && dest < locals && row.left >= locals && value == index &&
                    rows[index - 1].destination == row.left && rows[index - 1].opcode != ScalarOp.CALL &&
                    rows[index - 1].opcode != ScalarOp.REFERENCE
                ) {
                    // A tee can use the assigned local directly, including in an exit map.
                    rows[index - 1].destination = dest
                    bind(dest, value)
                    row.destination = row.left
                    row.left = dest
                }
                copy(row, value)
            }
            ScalarOp.CONST, ScalarOp.GLOBAL_GET -> bind(dest, result)
            ScalarOp.GLOBAL_SET -> row.destination = register(dest)
            ScalarOp.NUMERIC, ScalarOp.CHECKED -> {
                val op = row.left
                row.leftName = values[dest]
                row.rightName = values[row.right]
                if (row.opcode == ScalarOp.CHECKED) snapshot(row)
                else if (row.foldWide(rows)) return bind(dest, result)
                else if (row.simplifyI64(rows, result)) return
                else if (reuse(rows, row, op, row.leftName, row.rightName, result)) return
                row.left = (op shl 8) or register(dest)
                row.right = register(row.right)
                bind(dest, result)
            }
            ScalarOp.SIMD, ScalarOp.SIMD_MEMORY -> {
                if (row.opcode == ScalarOp.SIMD_MEMORY) snapshot(row)
                val count = row.simdArity
                // Resolve all inputs before reusing the first stack slot for the result.
                if (count > 0) {
                    row.leftName = values[dest]
                    row.left = register(dest)
                }
                if (count > 1) {
                    row.rightName = values[dest + 1]
                    row.right = register(dest + 1)
                }
                if (count > 2) {
                    row.thirdName = values[dest + 2]
                    row.third = register(dest + 2)
                }
                if (row.simd.operation.result != null) bind(dest, result)
            }
            ScalarOp.LOAD -> {
                row.leftName = values[row.left ushr 8]
                snapshot(row)
                row.left = (register(row.left ushr 8) shl 8) or (row.left and 255)
                bind(dest, result)
            }
            ScalarOp.STORE -> {
                snapshot(row)
                row.left = (register(dest) shl 8) or row.left
                row.destination = register(dest + 1)
            }
            ScalarOp.SELECT -> {
                val condition = values[dest + 2]
                val choice = when {
                    values[dest] == values[dest + 1] -> dest
                    condition > 0 && rows[condition - 1].opcode == ScalarOp.CONST ->
                        if (rows[condition - 1].left != 0) dest else dest + 1
                    else -> -1
                }
                if (choice >= 0) return move(row, choice)
                row.left = register(dest) or (register(dest + 1) shl 8)
                row.right = register(dest + 2)
                bind(dest, result)
            }
            ScalarOp.UNARY -> {
                val input = values[dest]
                row.leftName = input
                if (input > 0 && rows[input - 1].opcode == ScalarOp.CONST) {
                    row.constant(pureI32Unary(row.right, rows[input - 1].left))
                } else {
                    if (reuse(rows, row, row.right, input, 0, result)) return
                    row.left = register(dest)
                }
                bind(dest, result)
            }
            ScalarOp.EXTRACT, ScalarOp.MATCH -> {
                row.left = (row.left and 255.inv()) or register(row.left and 255)
                bind(dest, result)
            }
            ScalarOp.RETURN -> {
                row.left = register(row.left)
                if (dest != 0 && row.operation and ScalarOp.IMMEDIATE == 0) row.right = register(row.right)
            }
            ScalarOp.IF_TRUE, ScalarOp.IF_FALSE, ScalarOp.TABLE -> row.left = register(row.left)
            ScalarOp.REFERENCE -> {
                // Keep pre-read aliases for an unpaid guard failure. Never common
                // two reads solely because their receiver and field match.
                snapshot(row)
                bind(dest, result)
            }
            ScalarOp.INVOKE -> {
                // Materialize the entire frame. Results are distinct opaque definitions
                // outside both the defining-row and block-argument namespaces.
                finish(row.height)
                val first = -1 - (rows.size + index + 1) * values.size
                for (i in 0 until row.right) bind(dest + i, first - i)
            }
            ScalarOp.CALL -> {
                // All arguments must be in consecutive registers, including on a slow exit.
                if (mixed && row.height > 0) row.recovery = layout(row.height)
                materialize(dest)
                bind(dest, result)
            }
            ScalarOp.END -> finish(row.height)
            ScalarOp.RESUME -> snapshot(row)
            ScalarOp.JUMP -> Unit
            ScalarOp.SKIP -> row.omitted = true
            else -> binary(rows, index)
        }
    }

    private fun move(row: ScalarRow, source: Int) {
        row.operation = ScalarOp.MOVE
        row.left = source
        copy(row, values[source])
    }

    private fun copy(row: ScalarRow, value: Int) {
        val dest = row.destination
        row.left = register(row.left)
        if (dest == row.left || dest < locals && values[dest] == value) {
            row.omitted = true
            return
        }
        bind(dest, value)
        if (dest >= locals && row.left < locals) {
            copies[dest] = row
            row.omitted = true
        }
    }

    // Let liveness discard unused producers. A folded result never cancels a potential trap.
    private fun ScalarRow.constant(value: Int, high: Int = 0) {
        operation = ScalarOp.CONST
        left = value
        right = high
        leftName = 0
        rightName = 0
    }

    private val ScalarRow.literalBits: Long get() = (right.toLong() shl 32) or left.toUInt().toLong()

    private fun ScalarRow.foldWide(rows: List<ScalarRow>): Boolean {
        if (leftName <= 0 || rightName <= 0) return false
        val a = rows[leftName - 1]
        val b = rows[rightName - 1]
        if (a.opcode != ScalarOp.CONST || b.opcode != ScalarOp.CONST) return false
        val bits = pureWideNumeric(left, a.literalBits, b.literalBits)
        // Do not embed a host's choice of arithmetic NaN payload in a portable plan.
        when (checkNotNull(numericOperator(left)).result) {
            ValType.F32 -> if (Float.fromBits(bits.toInt()).isNaN()) return false
            ValType.F64 -> if (Double.fromBits(bits).isNaN()) return false
            else -> Unit
        }
        constant(bits.toInt(), (bits ushr 32).toInt())
        return true
    }

    /** Reduce only integer operators. Equal float inputs can be NaNs or produce signed zero. */
    private fun ScalarRow.simplifyI64(rows: List<ScalarRow>, result: Int): Boolean {
        val op = left
        if (op !in 0x51..0x5a && op !in 0x7c..0x8a) return false
        if (leftName == rightName) {
            when (op) {
                0x83, 0x84 -> move(this, destination)
                in 0x51..0x5a, 0x7d, 0x85 -> {
                    constant(pureWideNumeric(op, 0L, 0L).toInt())
                    bind(destination, result)
                }
                else -> return false
            }
            return true
        }
        val swap = leftName > 0 && rows[leftName - 1].opcode == ScalarOp.CONST && op.commutativeInteger()
        val name = if (swap) leftName else rightName
        if (name <= 0 || rows[name - 1].opcode != ScalarOp.CONST) return false
        val literal = rows[name - 1].literalBits
        when {
            op.isIdentity(literal) -> move(this, if (swap) right else destination)
            op.isAbsorbing(literal) -> {
                constant(literal.toInt(), (literal ushr 32).toInt())
                bind(destination, result)
            }
            else -> return false
        }
        return true
    }

    private fun binary(rows: List<ScalarRow>, index: Int) {
        val row = rows[index]
        var left = values[row.left]
        var immediate = row.operation and ScalarOp.IMMEDIATE != 0
        if (!immediate) {
            val right = values[row.right]
            if (right > 0 && rows[right - 1].opcode == ScalarOp.CONST) {
                row.right = rows[right - 1].left
                row.operation = row.operation or ScalarOp.IMMEDIATE
                immediate = true
            } else if (left > 0 && rows[left - 1].opcode == ScalarOp.CONST &&
                (row.opcode.commutativeInteger() || row.opcode in 0x48..0x4f)
            ) {
                // Both producers have already run. Swap only the uses and reverse ordered comparisons.
                if (row.opcode in 0x48..0x4f) row.operation = row.operation xor 2
                row.left = row.right
                row.right = rows[left - 1].left
                row.operation = row.operation or ScalarOp.IMMEDIATE
                left = right
                immediate = true
            } else row.rightName = right
        }
        row.leftName = left
        if (row.target == null) {
            val right = if (immediate) row.right else values[row.right]
            val opcode = row.opcode
            when {
                immediate && left > 0 && rows[left - 1].opcode == ScalarOp.CONST ->
                    row.constant(pureI32Binary(opcode, rows[left - 1].left, right))
                immediate && opcode.isIdentity(right.toLong()) -> return move(row, row.left)
                immediate && opcode.isAbsorbing(right.toLong()) -> row.constant(right)
                !immediate && left == right && opcode in 0x71..0x72 -> return move(row, row.left)
                !immediate && left == right && (opcode in 0x46..0x4f || opcode == 0x6b || opcode == 0x73) ->
                    row.constant(pureI32Binary(opcode, 0, 0))
            }
            if (row.opcode == ScalarOp.CONST) return bind(row.destination, index + 1)
            val op = row.operation and (255 or ScalarOp.IMMEDIATE)
            if (reuse(rows, row, op, left, right, index + 1)) return
        }
        row.left = register(row.left)
        if (!immediate) row.right = register(row.right)
        if (row.target == null) bind(row.destination, index + 1)
    }

    private fun reuse(rows: List<ScalarRow>, row: ScalarRow, op: Int, left: Int, right: Int, result: Int): Boolean {
        val table = expressions ?: ScalarExpressions(rows, values, locals).also { expressions = it }
        // Canonicalize the key only. A successful chain still uses the original operand order.
        val slot = if (left > right && op.commutativeInteger()) table.lookup(op, right, left, result)
        else table.lookup(op, left, right, result)
        if (slot < 0) return false
        move(row, slot)
        return true
    }
}

private fun Int.commutativeInteger(): Boolean = when (this) {
    0x46, 0x47, 0x6a, 0x6c, in 0x71..0x73, 0x51, 0x52, 0x7c, 0x7e, in 0x83..0x85 -> true
    else -> false
}

private fun Int.isIdentity(right: Long): Boolean = when (this) {
    0x6a, 0x6b, 0x72, 0x73, 0x7c, 0x7d, 0x84, 0x85 -> right == 0L
    0x6c, 0x7e -> right == 1L
    0x71, 0x83 -> right == -1L
    in 0x74..0x78 -> right.toInt() and 31 == 0
    in 0x86..0x8a -> right.toInt() and 63 == 0
    else -> false
}

private fun Int.isAbsorbing(right: Long): Boolean = when (this) {
    0x6c, 0x71, 0x7e, 0x83 -> right == 0L
    0x72, 0x84 -> right == -1L
    else -> false
}

/** A collision just loses an optimization. Compare the complete expression before reusing a definition. */
private class ScalarExpressions(
    private val rows: List<ScalarRow>,
    private val values: IntArray,
    private val locals: Int,
) {
    private val entries = IntArray(32 * 4)

    fun lookup(op: Int, left: Int, right: Int, definition: Int): Int {
        val index = ((op * 31 + left) * 31 + right) and 31
        val pos = index * 4
        if (entries[pos] == op && entries[pos + 1] == left && entries[pos + 2] == right) {
            val previous = entries[pos + 3]
            val slot = rows[previous - 1].destination
            if (slot < locals && values[slot] == previous) return slot
        }
        entries[pos] = op
        entries[pos + 1] = left
        entries[pos + 2] = right
        entries[pos + 3] = definition
        return -1
    }
}

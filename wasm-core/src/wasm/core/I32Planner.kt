package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ValType

/**
 * A bounded plan for closed i32 functions and individual loops. Operands have fixed
 * slots relative to the frame, so a group of producers, an arithmetic operation
 * and a local assignment can run without intermediate stack traffic.
 *
 * Each group starts at a Wasm instruction boundary. [I32Site] maps it back
 * to the interpreter. Trailing exit rows point back to the original group.
 */
internal class I32Scope(
    val body: List<Instr>,
    val parent: I32Scope?,
    val enteredAt: Int,
    val kind: ControlKind,
    val base: Int,
    val results: Int,
)

internal class I32Site(val scope: I32Scope, val pc: Int, val height: Int) {
    // Cost on entry by fallthrough, before any part of a fused row.
    var offset = 0
}

/**
 * The high bits hold a source count during planning. The final code uses
 * them for signed checkpoint adjustments on control transfers. Next are the
 * destination and two operands. A conditional binary row repurposes the
 * destination for its jump target. Other branches carry it in the last word.
 * A nonzero destination on IF_TRUE marks a tee condition in a local slot.
 * On END_LOOP it holds the one-based index of an escaping branch.
 * On RETURN it holds a fused binary opcode, or zero to return a slot.
 * A conditional RETURN also records the slot read by the taken branch.
 * A binary immediate normally has one input slot. For a pair its upper
 * bytes encode the inner slot and opcode. The last word is the constant.
 * EXTRACT packs a five-bit unsigned shift above the input slot and keeps
 * the full 32-bit mask in the last word.
 * Loads pack the address slot above their one-byte Wasm opcode. A call may
 * pack a nontrapping argument operation above its left operand slot.
 */
internal object I32Op {
    const val MOVE = 0
    const val CONST = 1
    const val CALL = 2
    const val RETURN = 3
    const val JUMP = 4
    const val IF_TRUE = 5
    const val IF_FALSE = 6
    const val LOAD = 7
    const val ENTER = 8
    const val STORE = 9
    const val SELECT = 10
    const val EQZ = 11
    const val TABLE = 12
    const val END_LOOP = 13
    const val EXTRACT = 14

    // Arithmetic rows retain their one-byte Wasm opcode.
    const val IMMEDIATE = 0x100
    const val BRANCH = 0x200
    const val COST_SHIFT = 10
    const val WIDTH = 4
}

private const val MAX_INSTRUCTIONS = 1024
private const val MAX_NESTING = 32
private const val MAX_LOCAL_LOOKBACK = 8
private const val MAX_SLOTS = 128
private const val MAX_DEPTH = 128
private const val MIN_STRAIGHT_LINE_LENGTH = 16
private const val MAX_CACHE_ENTRIES = 128
internal const val MAX_I32_PLAN_WORDS_PER_STORE = 32 * 1024

/**
 * Per-store cache, including ineligible functions. Keep the instruction and
 * scratch budgets independent of the number of instantiations and functions.
 * A saturated cache always falls back to the normal dispatcher.
 */
internal class I32PlanCache {
    private class Entry(
        val instance: Instance,
        val index: Int,
        val body: List<Instr>,
        val kind: ControlKind,
        val program: I32Program?,
        val next: Entry?,
    )

    private var buckets: Array<Entry?>? = null
    private var size = 0
    var usedWords: Int = 0
        private set

    fun plan(frame: GuestCallFrame, control: GuestControlFrame): I32Program? {
        // A module may have thousands of functions, including many that are
        // ineligible. Keep a miss cheap even when the cache is full. Never
        // hash the instruction tree itself, which can be arbitrarily deep.
        val slot = frame.functionIndex and (MAX_CACHE_ENTRIES - 1)
        var entry = buckets?.get(slot)
        while (entry != null) {
            if (entry.instance === frame.instance && entry.index == frame.functionIndex &&
                entry.body === control.body && entry.kind == control.kind
            ) return entry.program
            entry = entry.next
        }
        if (size >= MAX_CACHE_ENTRIES) return null
        return insert(frame, control, slot)
    }

    private fun insert(frame: GuestCallFrame, control: GuestControlFrame, slot: Int): I32Program? {
        val remainingWords = MAX_I32_PLAN_WORDS_PER_STORE - usedWords
        if (remainingWords <= 0) return null
        val entries = buckets ?: arrayOfNulls<Entry>(MAX_CACHE_ENTRIES).also { buckets = it }
        val program = planI32Body(frame, control)?.takeIf { it.storageWords <= remainingWords }
        if (program != null) usedWords += program.storageWords
        entries[slot] = Entry(frame.instance, frame.functionIndex, control.body, control.kind, program, entries[slot])
        size++
        return program
    }
}

private fun planI32Body(frame: GuestCallFrame, control: GuestControlFrame): I32Program? {
    val type = frame.type
    if (frame.localCount > MAX_SLOTS || control.body.size > MAX_INSTRUCTIONS) return null
    val loop = control.kind == ControlKind.Loop
    if (!loop && type.results.singleOrNull() != ValType.I32) return null
    if (!loop && control.body.size < MIN_STRAIGHT_LINE_LENGTH && control.body.none { it.mayContainLoopOrCall() }) {
        return null
    }
    if (type.params.any { it != ValType.I32 }) return null
    val instance = frame.instance
    val localIndex = frame.functionIndex - instance.module.importedFunctionCount
    val function = instance.module.functions.getOrNull(localIndex) ?: return null
    if (function.locals.any { it != ValType.I32 }) return null
    val root = I32Scope(control.body, null, 0, control.kind, 0, control.resultCount)
    return I32Planner(frame.functionIndex, type.params.size, frame.localCount, loop).build(root, instance)
}

private fun Instr.mayContainLoopOrCall(): Boolean =
    this is Instr.Block || this is Instr.Loop || this is Instr.If || this is Instr.Call

private class I32Planner(
    val function: Int,
    val parameters: Int,
    val locals: Int,
    val loopRoot: Boolean,
) {
    private class Label(val arity: Int, var address: Int = -1)
    private class Row(
        val site: I32Site,
        val operation: Int,
        val destination: Int,
        val left: Int,
        val right: Int,
        val target: Label?,
    )

    // An isolated loop can jump to an enclosing label it does not own.
    // The branch can stay in the plan until the edge is actually taken.
    private val outer = Label(0)
    private fun branchTarget(depth: Int, conditional: Boolean = true): Label? {
        if (depth !in labels.indices) return if (loopRoot && conditional) outer else null
        return labels[labels.lastIndex - depth].takeIf { it.arity == 0 }
    }

    private val rows = mutableListOf<Row>()
    private val labels = ArrayDeque<Label>()
    private var instructions = 0
    private var height = 0
    private var peak = 0
    private var recursive = false
    private var loop = loopRoot
    private var usesMemory = false
    private val tables = mutableListOf<List<Label>>()
    private var targets = 0

    fun build(root: I32Scope, instance: Instance): I32Program? {
        if (!body(root) || (!recursive && !loop && instructions < MIN_STRAIGHT_LINE_LENGTH)) return null
        if (usesMemory && instance.memories.firstOrNull()?.indexType != IndexType.I32) return null
        if (height != root.results || peak < 1 || locals + peak > MAX_SLOTS) return null
        val limits = instance.store.config.limits
        // Reserve the unfused operand peak for every active frame. The
        // executor tightens this bound for values already on the stack.
        val depth = minOf(if (recursive) MAX_DEPTH else 1, limits.maxFrames, limits.maxValueStackSlots / peak)
        if (depth == 0) return null
        emit(root, root.body.size, if (loopRoot) I32Op.END_LOOP else I32Op.RETURN, left = locals, cost = 0)
        // A path's exact cost at a row is its static fallthrough offset plus
        // a running correction for taken branches. Calls reset the budget,
        // so their continuations start a new sequence at offset zero.
        var offset = 0
        var exits = 0
        for (row in rows) {
            if (row.target === outer) exits++
            val count = row.operation ushr I32Op.COST_SHIFT
            val call = row.operation and 255 == I32Op.CALL
            row.site.offset = offset
            offset = if (call) 0 else offset + count
        }
        // Put side exits after the normal end. The fast path keeps ordinary
        // branches, and only a taken exit restores the original instruction.
        val code = IntArray((rows.size + exits) * I32Op.WIDTH)
        var nextExit = rows.size
        // Only pure arithmetic plans use the combined dispatcher.
        // Match while writing each row. Preserve all original indices
        // so other branches and checkpoint offsets need no adjustment.
        val pairs = !recursive && !usesMemory
        for ((i, row) in rows.withIndex()) {
            val pos = i * I32Op.WIDTH
            val after = row.site.offset + (row.operation ushr I32Op.COST_SHIFT)
            val delta = when {
                // A slow call resumes after computing any fused argument. A
                // branch into this row must still land before that argument.
                row.operation and 255 == I32Op.CALL -> after - 1
                row.target === outer -> 0
                row.target == null -> after
                else -> {
                    val to = row.target.address
                    (if (to <= i) 0 else after) - rows[to].site.offset
                }
            }
            code[pos] = (row.operation and ((1 shl I32Op.COST_SHIFT) - 1)) or (delta shl I32Op.COST_SHIFT)
            val branch = row.operation and I32Op.BRANCH != 0
            val target = if (row.target === outer) {
                val exit = nextExit++
                code[exit * I32Op.WIDTH] = I32Op.END_LOOP
                code[exit * I32Op.WIDTH + 1] = i + 1
                exit
            } else row.target?.address
            // A taken forward branch can terminate a recursive call with
            // a single read. Neither the comparison nor the return polls.
            // Keep the original target for any other incoming edges.
            if (recursive && branch && target != null && target > i && target < rows.size) {
                val end = rows[target]
                if (end.operation and 255 == I32Op.RETURN && end.destination == 0) {
                    val count = after + (end.operation ushr I32Op.COST_SHIFT)
                    val flags = row.operation and (I32Op.BRANCH or I32Op.IMMEDIATE)
                    code[pos] = I32Op.RETURN or flags or (count shl I32Op.COST_SHIFT)
                    code[pos + 1] = end.left
                    code[pos + 2] = ((row.operation and 255) shl 8) or row.left
                    code[pos + 3] = row.right
                    continue
                }
            }
            code[pos + 1] = if (branch) checkNotNull(target) else row.destination
            code[pos + 2] = row.left
            code[pos + 3] = if (branch) row.right else target ?: row.right
            if (pairs && row.destination >= locals && row.target == null && i < rows.lastIndex) {
                joinArithmetic(code, pos, row, rows[i + 1])
            }
        }
        return I32Program(
            code, Array(rows.size) { rows[it].site }, parameters, locals, locals + peak, depth,
            instance.store.config.checkpointInterval, instructions, usesMemory, recursive,
            Array(tables.size) { i -> IntArray(tables[i].size) { j -> tables[i][j].address } },
        )
    }

    // Only control transfers use cost corrections. Both operators are
    // nontrapping and the next site's offset already includes their costs.
    private fun joinArithmetic(code: IntArray, pos: Int, first: Row, second: Row) {
        val inner = first.operation and 255
        val outer = second.operation and 255
        if (first.site.scope !== second.site.scope || second.target != null ||
            !inner.isPureBinary() || !outer.isPureBinary()
        ) return
        val operands = if (first.operation and I32Op.IMMEDIATE != 0) {
            if (second.operation and I32Op.IMMEDIATE != 0 ||
                second.right != first.destination || second.left == first.destination
            ) return
            (first.left shl 8) or second.left
        } else {
            // (a op b) op constant can use the same a op (b op constant)
            // row for associative i32 operators, including wrapping add/mul.
            if (second.operation and I32Op.IMMEDIATE == 0 || second.left != first.destination ||
                inner != outer || !inner.isAssociative()
            ) return
            code[pos + 3] = second.right
            (first.right shl 8) or first.left
        }
        // Keep the outer operation on the regular binary path. Slots fit
        // in one byte, so an inner opcode cannot alias an ordinary input.
        code[pos] = outer or I32Op.IMMEDIATE
        code[pos + 1] = second.destination
        code[pos + 2] = (inner shl 16) or operands
    }

    // Consume a shift only if the two operators are adjacent in the
    // same input block, with no intermediate local write or branch.
    private fun joinExtraction(scope: I32Scope, pc: Int, dest: Int, left: Int, mask: Int, cost: Int): Boolean {
        val shift = rows.lastOrNull() ?: return false
        val length = shift.operation ushr I32Op.COST_SHIFT
        if (shift.site.scope !== scope || shift.site.pc + length != pc ||
            shift.operation != (0x76 or I32Op.IMMEDIATE or (length shl I32Op.COST_SHIFT)) ||
            left < locals || shift.destination != left
        ) return false
        val input = ((shift.right and 31) shl 8) or shift.left
        val operation = I32Op.EXTRACT or ((length + cost) shl I32Op.COST_SHIFT)
        rows[rows.lastIndex] = Row(shift.site, operation, dest, input, mask, null)
        return true
    }

    private fun emit(
        scope: I32Scope,
        pc: Int,
        op: Int,
        dest: Int = 0,
        left: Int = 0,
        right: Int = 0,
        target: Label? = null,
        cost: Int = 1,
    ) {
        if (USE_I32_BIT_EXTRACTION && op == (0x71 or I32Op.IMMEDIATE) &&
            joinExtraction(scope, pc, dest, left, right, cost)
        ) return
        // A block has no entry edge other than fallthrough. Charge its entry
        // with its first row. Keep loop headers and parked calls distinct.
        val mergeEntry = pc == 0 && scope.kind == ControlKind.Block &&
            op != I32Op.CALL && rows.lastOrNull()?.operation?.and(255) == I32Op.ENTER
        // List.removeLast() would require Android API 35 with a recent compile SDK.
        val entry = if (mergeEntry) rows.removeAt(rows.lastIndex) else null
        val site = entry?.site ?: I32Site(scope, pc, height)
        val total = cost + ((entry?.operation ?: 0) ushr I32Op.COST_SHIFT)
        rows += Row(site, op or (total shl I32Op.COST_SHIFT), dest, left, right, target)
    }

    private fun body(scope: I32Scope): Boolean {
        val body = scope.body
        if (labels.size >= MAX_NESTING || body.size > MAX_INSTRUCTIONS - instructions) return false
        instructions += body.size
        val isLoop = scope.kind == ControlKind.Loop
        val label = if (isLoop) Label(0, rows.size) else Label(scope.results)
        labels.addLast(label)
        var pc = 0
        while (pc < body.size) {
            val first = body[pc]
            val top = locals + height
            val available = height - scope.base
            val load = when {
                first is Instr.Load -> first
                first is Instr.FcIndex && first.isProducer() -> body.getOrNull(pc + 1) as? Instr.Load
                else -> null
            }
            if (load != null) {
                val n = planLoad(scope, pc, load, (first as? Instr.FcIndex)?.index)
                if (n == 0) return false
                pc += n
                continue
            }
            if (first.isProducer() || first.isBinary()) {
                val n = expression(scope, pc)
                if (n == 0) return false
                pc += n
                continue
            }
            when (first) {
                is Instr.FcIndex -> {
                    if (first.opcode !in 0x21..0x22 || first.index !in 0 until locals || available < 1) return false
                    emit(scope, pc, I32Op.MOVE, first.index, top - 1)
                    if (first.opcode == 0x21) height--
                }
                is Instr.Store -> {
                    if (available < 2 || first.memoryIndex != 0 || first.offset > Int.MAX_VALUE.toULong()) return false
                    if (first.opcode != 0x36 && first.opcode !in 0x3a..0x3b) return false
                    usesMemory = true
                    emit(scope, pc, I32Op.STORE, top - 2, first.opcode, first.offset.toInt())
                    height -= 2
                }
                is Instr.Simple -> {
                    if (first.opcode != 0x45 || available == 0) return false
                    emit(scope, pc, I32Op.EQZ, top - 1)
                }
                Instr.Select -> {
                    if (available < 3) return false
                    emit(scope, pc, I32Op.SELECT, top - 3)
                    height -= 2
                }
                is Instr.BrTable -> {
                    if (available == 0 || pc != body.lastIndex) return false
                    if (first.rawTargets.size >= MAX_INSTRUCTIONS - targets) return false
                    val choices = mutableListOf<Label>()
                    for (depth in first.rawTargets + first.defaultTarget) {
                        if (depth !in labels.indices) return false
                        val label = labels[labels.lastIndex - depth]
                        if (label.arity != 0) return false
                        choices += label
                    }
                    targets += choices.size
                    emit(scope, pc, I32Op.TABLE, left = top - 1, right = tables.size)
                    tables += choices
                    height = scope.base + scope.results
                }
                is Instr.Call -> {
                    if (loopRoot || first.funcIndex != function || available < parameters) return false
                    recursive = true
                    emit(scope, pc, I32Op.CALL, top - parameters)
                    height += 1 - parameters
                }
                is Instr.Br, is Instr.BrIf -> {
                    val depth = if (first is Instr.Br) first.depth else (first as Instr.BrIf).depth
                    val target = branchTarget(depth, conditional = first is Instr.BrIf) ?: return false
                    if (first is Instr.BrIf) {
                        if (available == 0) return false
                        emit(scope, pc, I32Op.IF_TRUE, left = top - 1, target = target)
                        height--
                    } else {
                        if (pc != body.lastIndex) return false
                        emit(scope, pc, I32Op.JUMP, target = target)
                        height = scope.base + scope.results
                    }
                }
                Instr.Return -> {
                    if (loopRoot || available < 1 || pc != body.lastIndex) return false
                    emit(scope, pc, I32Op.RETURN, left = top - 1)
                    height = scope.base + scope.results
                }
                is Instr.Block, is Instr.Loop, is Instr.If -> {
                    if (!control(scope, pc, first)) return false
                }
                else -> return false
            }
            peak = maxOf(peak, height)
            pc++
        }
        labels.removeLast()
        if (!isLoop) label.address = rows.size
        return height == scope.base + scope.results
    }

    private fun control(parent: I32Scope, pc: Int, instruction: Instr): Boolean {
        val type = when (instruction) {
            is Instr.Block -> instruction.blockType
            is Instr.Loop -> instruction.blockType
            is Instr.If -> instruction.blockType
            else -> return false
        }
        val results = when {
            type == BlockType.Empty -> 0
            type is BlockType.Single && type.type == ValType.I32 -> 1
            else -> return false
        }
        if (instruction is Instr.If) {
            if (height <= parent.base) return false
            val otherwise = Label(0)
            val exit = Label(0)
            if (!fuseIfCondition(parent, otherwise)) {
                emit(parent, pc, I32Op.IF_FALSE, left = locals + height - 1, target = otherwise)
            }
            val base = --height
            if (!body(I32Scope(instruction.thenBody, parent, pc, ControlKind.If, base, results))) return false
            emit(parent, pc + 1, I32Op.JUMP, target = exit, cost = 0)
            otherwise.address = rows.size
            height = base
            if (!body(I32Scope(instruction.elseBody, parent, pc, ControlKind.If, base, results))) return false
            exit.address = rows.size
            return true
        }
        emit(parent, pc, I32Op.ENTER)
        return if (instruction is Instr.Block) {
            body(I32Scope(instruction.body, parent, pc, ControlKind.Block, height, results))
        } else {
            loop = true
            body(I32Scope((instruction as Instr.Loop).body, parent, pc, ControlKind.Loop, height, results))
        }
    }

    /**
     * Use the opposite comparison to skip the then arm of an if. Only
     * fold a comparison in the same scope, retaining its original entry
     * site, peak, source cost and signedness.
     */
    private fun fuseIfCondition(scope: I32Scope, otherwise: Label): Boolean {
        val row = rows.lastOrNull() ?: return false
        if (row.site.scope !== scope || row.target != null || row.destination != locals + height - 1) return false
        val op = row.operation and 255
        val inverse = when (op) {
            0x46, 0x47 -> op xor 1 // eq and ne
            in 0x48..0x4f -> op xor 6 // lt and ge, gt and le
            else -> return false
        }
        val count = (row.operation ushr I32Op.COST_SHIFT) + 1
        val branch = inverse or I32Op.BRANCH or (row.operation and I32Op.IMMEDIATE)
        rows[rows.lastIndex] = Row(row.site, branch or (count shl I32Op.COST_SHIFT), 0, row.left, row.right, otherwise)
        return true
    }

    /** A local address and a local result can both stay in their slots. */
    private fun planLoad(scope: I32Scope, pc: Int, load: Instr.Load, addressLocal: Int?): Int {
        if (load.memoryIndex != 0 || load.offset > Int.MAX_VALUE.toULong()) return 0
        if (load.opcode != 0x28 && load.opcode !in 0x2c..0x2f) return 0
        if (addressLocal == null && height == scope.base) return 0
        val length = if (addressLocal == null) 1 else 2
        val tee = teeBranch(scope, pc + length)
        val set = (scope.body.getOrNull(pc + length) as? Instr.FcIndex)?.takeIf { it.opcode == 0x21 || tee != null }
        if (set != null && set.index !in 0 until locals) return 0
        val cost = if (set == null) length else length + 1
        val at = if (addressLocal == null) height - 1 else height
        usesMemory = true
        peak = maxOf(peak, at + 1)
        val address = addressLocal ?: (locals + at)
        emit(
            scope, pc, I32Op.LOAD, set?.index ?: (locals + at),
            (address shl 8) or load.opcode, load.offset.toInt(), cost = cost,
        )
        height = if (set == null) at + 1 else at
        if (tee != null) {
            emitTeeBranch(scope, pc + cost, checkNotNull(set).index, tee)
            return cost + 1
        }
        return cost
    }

    /** Keep a tee followed immediately by br_if in its local slot. */
    private fun teeBranch(scope: I32Scope, pc: Int): Label? {
        val tee = scope.body.getOrNull(pc) as? Instr.FcIndex ?: return null
        if (tee.opcode != 0x22) return null
        val branch = scope.body.getOrNull(pc + 1) as? Instr.BrIf ?: return null
        return branchTarget(branch.depth)
    }

    private fun emitTeeBranch(scope: I32Scope, pc: Int, local: Int, target: Label) {
        // A slow exit here resumes at br_if, with the local already assigned.
        // Mark the omitted operand for reconstruction only on that cold path.
        emit(scope, pc, I32Op.IF_TRUE, dest = 1, left = local, target = target)
    }

    private fun Instr?.isProducer(): Boolean =
        this is Instr.I32Const || (this is Instr.FcIndex && opcode == 0x20 && index in 0 until locals)

    private fun Int.isPureBinary(): Boolean =
        this in 0x46..0x4f || this in 0x6a..0x6c || this in 0x71..0x78

    private fun Int.isAssociative(): Boolean =
        this == 0x6a || this == 0x6c || this in 0x71..0x73

    private fun Instr?.isBinary(): Boolean = this is Instr.Simple && opcode.isPureBinary()

    /**
     * A standalone local.get under a short, pure expression can supply the
     * left input directly. Stay in one scope, never cross a local write,
     * memory access, control transfer or any other possible exit. The caller
     * charges the removed read and preserves the original operand peak.
     */
    private fun takeLeftLocal(scope: I32Scope, slot: Int): Int? {
        for (i in rows.lastIndex downTo maxOf(0, rows.size - MAX_LOCAL_LOOKBACK)) {
            val row = rows[i]
            if (row.site.scope !== scope || row.target != null || row.destination < slot) return null
            val op = row.operation and 255
            if (row.destination == slot) {
                val cost = row.operation ushr I32Op.COST_SHIFT
                if (op != I32Op.MOVE || row.left >= locals || cost != 1) return null
                rows.removeAt(i)
                return row.left
            }
            // These rows read only locals and operand slots above the
            // candidate. A fallthrough label may precede the read, never
            // enter the middle of this expression.
            if (op != I32Op.MOVE && op != I32Op.CONST && !op.isPureBinary()) return null
        }
        return null
    }

    // When two constants differ in one bit, setting that bit maps exactly
    // those two patterns to their union. This also handles the sign bit.
    // The local is only read, so both comparisons observe the same value.
    private fun comparePair(scope: I32Scope, pc: Int, local: Int, value: Int, opcode: Int): Boolean {
        val body = scope.body
        if (pc + 6 >= body.size || body[pc + 5].opcode != opcode) return false
        val combine = if (opcode == 0x46) 0x72 else 0x71 // eq + or, ne + and
        if (body[pc + 6].opcode != combine) return false
        val other = body[pc + 3] as? Instr.FcIndex ?: return false
        if (other.opcode != 0x20 || other.index != local) return false
        val second = (body[pc + 4] as? Instr.I32Const)?.value ?: return false
        val mask = value xor second
        if (mask.countOneBits() != 1) return false
        peak = maxOf(peak, height + 3)
        val out = locals + height
        emit(scope, pc, 0x72 or I32Op.IMMEDIATE, out, local, mask, cost = 3)
        height++
        emit(scope, pc + 3, opcode or I32Op.IMMEDIATE, out, out, value or second, cost = 4)
        return true
    }

    /** Fuse adjacent producers and eligible local reads below pure operands. */
    private fun expression(scope: I32Scope, pc: Int): Int {
        val body = scope.body
        val first = body[pc]
        val next = body.getOrNull(pc + 1)
        if (first is Instr.FcIndex) {
            val inverted = next is Instr.Simple && next.opcode == 0x45
            val branch = if (inverted) body.getOrNull(pc + 2) else next
            if (branch is Instr.BrIf) {
                val target = branchTarget(branch.depth) ?: return 0
                val op = if (inverted) I32Op.IF_FALSE else I32Op.IF_TRUE
                // A slow exit replays local.get and the optional eqz. Neither
                // can trap or modify a local, and the original peak still counts.
                val length = if (inverted) 3 else 2
                peak = maxOf(peak, height + 1)
                emit(scope, pc, op, left = first.index, target = target, cost = length)
                return length
            }
        }
        if (first is Instr.FcIndex && scope.kind == ControlKind.Function && pc == body.lastIndex) {
            // A final local.get can return its value directly.
            emit(scope, pc, I32Op.RETURN, left = first.index)
            peak = maxOf(peak, ++height)
            return 1
        }
        // Zero, one or two producers may be adjacent to a binary operator.
        // Consume any missing inputs from the existing operand slots.
        val producers = when {
            first.isBinary() -> 0
            first is Instr.FcIndex && next.isProducer() && body.getOrNull(pc + 2).isBinary() -> 2
            next.isBinary() -> 1
            else -> -1
        }
        val binary = producers >= 0
        val consumed = if (binary) 2 - producers else 0
        if (height - scope.base < consumed) return 0
        val pushed = if (binary) producers else 1
        peak = maxOf(peak, height + pushed)
        val out = locals + height - consumed
        val length = if (binary) producers + 1 else 1
        val consumer = body.getOrNull(pc + length)
        val tee = teeBranch(scope, pc + length)
        val set = (consumer as? Instr.FcIndex)?.takeIf { it.opcode == 0x21 || tee != null }
        if (set != null && set.index !in 0 until locals) return 0
        val branch = if (binary && consumer is Instr.BrIf) {
            branchTarget(consumer.depth) ?: return 0
        } else null
        val pushes = set == null && branch == null
        val cost = if (pushes) length else length + 1
        val destination = set?.index ?: out
        if (binary) {
            val savedRead = if (consumed == 2 && branch == null) takeLeftLocal(scope, out) else null
            val left = if (producers == 2) (first as Instr.FcIndex).index else savedRead ?: out
            val rhs = if (producers > 0) body[pc + producers - 1] else null
            val right = when (rhs) {
                is Instr.I32Const -> rhs.value
                is Instr.FcIndex -> rhs.index
                else -> out + 1
            }
            val flags = (if (rhs is Instr.I32Const) I32Op.IMMEDIATE else 0) or
                (if (branch != null) I32Op.BRANCH else 0)
            val opcode = body[pc + producers].opcode
            if (producers == 2 && rhs is Instr.I32Const && opcode in 0x46..0x47 &&
                comparePair(scope, pc, left, right, opcode)
            ) return 7
            if (producers == 2 && consumer is Instr.Call && !loopRoot &&
                consumer.funcIndex == function && parameters == 1
            ) {
                // Both inputs are local reads or constants and cannot trap.
                // The only possible exit is at the call with its argument ready.
                height++
                recursive = true
                emit(scope, pc + length, I32Op.CALL or flags, out, (opcode shl 8) or left, right, cost = length + 1)
                return length + 1
            }
            val sourceCost = if (savedRead != null) cost + 1 else cost
            // Keep a recursive caller’s final arithmetic and explicit return
            // together. Neither operation can suspend or trap.
            // Retain the pre-fusion operand peak and charge both operations.
            if (recursive && consumer === Instr.Return && pc + length == body.lastIndex) {
                emit(scope, pc, I32Op.RETURN or flags, opcode, left, right, cost = sourceCost + 1)
                height = scope.base + scope.results
                return length + 1
            }
            emit(scope, pc, opcode or flags, destination, left, right, branch, sourceCost)
        } else if (first is Instr.I32Const) {
            emit(scope, pc, I32Op.CONST, destination, first.value, cost = cost)
        } else {
            emit(scope, pc, I32Op.MOVE, destination, (first as Instr.FcIndex).index, cost = cost)
        }
        height += (if (pushes) 1 else 0) - consumed
        if (tee != null) {
            emitTeeBranch(scope, pc + cost, destination, tee)
            return cost + 1
        }
        return cost
    }
}

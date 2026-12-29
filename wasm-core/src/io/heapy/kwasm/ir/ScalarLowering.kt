package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.scalarAccess

internal const val MAX_INSTRUCTIONS = 1024
private const val MAX_NESTING = 32
internal const val MAX_REGISTERS = 128

/** Lower a validated function or a loop without an instance, execution stack or store. */
internal fun Module.lowerScalarBody(
    functionIndex: Int,
    body: List<Instr>,
    kind: ControlKind,
    code: ExecutableBody?,
    foldExtraction: Boolean,
    loopType: BlockType = BlockType.Empty,
    dispatchCalls: Boolean = false,
    cursor: LoweringCursor? = null,
    references: Boolean = false,
    terminalExits: Boolean = false,
): ScalarGraph? {
    require(!references || dispatchCalls)
    if (body.size > MAX_INSTRUCTIONS) return null
    val loop = kind == ControlKind.Loop
    if (!loop && kind != ControlKind.Function) return null
    val index = functionIndex - importedFunctionCount
    val function = localFunctions.getOrNull(index) ?: return null
    val type = localFunctions.type(index)
    val localCount = type.params.size + function.locals.size
    if (localCount > MAX_REGISTERS) return null
    val signature = if (loop) scalarSignature(loopType, references) ?: return null else type
    val root = ScalarScope(body, null, 0, kind, 0, signature)
    if (maxOf(root.parameters, root.results) > MAX_REGISTERS - localCount) return null
    // A numeric register program may leave opaque locals in the original guest frame.
    var domain = ScalarDomain.I32
    for (result in signature.results) {
        if (!result.representable(references)) return null
        domain = domain.include(result)
    }
    if (loop) for (param in signature.params) domain = domain.include(param)
    var retained: RetainedLocals? = null
    fun inspectLocals(types: List<ValType>, localBase: Int) {
        for ((i, t) in types.withIndex()) {
            if (t == ValType.I32) continue
            if (t.representable(references)) domain = domain.include(t)
            else {
                val mask = retained ?: RetainedLocals().also { retained = it }
                mask.add(localBase + i)
            }
        }
    }
    inspectLocals(type.params, 0)
    inspectLocals(function.locals, type.params.size)
    return ScalarLowering(this, functionIndex, localCount, retained, root, code, foldExtraction, dispatchCalls, domain,
        cursor, references, terminalExits && loop).build()
}

private val emptySignature = FuncType(emptyList(), emptyList())

private fun ValType.representable(references: Boolean): Boolean = registerTag != Scalar.NONE || references && this is RefType

private fun Module.scalarSignature(type: BlockType, references: Boolean): FuncType? = when (type) {
    BlockType.Empty -> emptySignature
    is BlockType.Single -> if (!type.type.representable(references)) null else FuncType(emptyList(), listOf(type.type))
    is BlockType.TypeIndex -> functionTypeByTypeIndex(type.index).takeIf { signature ->
        signature.params.size <= MAX_REGISTERS && signature.results.size <= MAX_REGISTERS &&
            signature.params.all { it.representable(references) } && signature.results.all { it.representable(references) }
    }
}

private fun Module.firstMemoryIs32Bit(): Boolean {
    val memory = if (importedMemoryCount == 0) memories.firstOrNull()?.type
    else imports.firstNotNullOf { (it.desc as? ImportDesc.Memory)?.type }
    return memory?.limits?.indexType == IndexType.I32
}

private fun List<Instr>.endsInFailure(): Boolean = when (lastOrNull()) {
    Instr.Unreachable, is Instr.Throw, Instr.ThrowRef, is Instr.Rethrow -> true
    else -> false
}

private class ScalarLowering(
    private val module: Module,
    val function: Int,
    val locals: Int,
    private val retained: RetainedLocals?,
    private val root: ScalarScope,
    private val rootCode: ExecutableBody?,
    private val foldExtraction: Boolean,
    private val dispatchCalls: Boolean,
    private var domain: ScalarDomain,
    private val cursor: LoweringCursor?,
    private val references: Boolean,
    private val terminalExits: Boolean,
) {
    private val loopRoot = root.kind == ControlKind.Loop
    private val parameters = root.signature.params.size
    // A scratch caller cannot own references. Only the original guest frame may retain them.
    private val canRecurse = !dispatchCalls && !loopRoot && root.results == 1 && retained == null

    // Lookahead must not cache speculative children or charge the store for a rejected plan.
    private operator fun ScalarScope.get(pc: Int): IrInstruction {
        if (pc !in body.indices) return IrInstruction.Exit
        val code = if (parent == null) rootCode else null
        val op = code.operation(body, pc)
        // Apply this to lookahead too. No fused read, set or tee may bypass the guard.
        if (retained != null && op.opcode in 0x20..0x22 && op.immediate in retained) return IrInstruction.Exit
        return op
    }

    // An isolated loop can jump to an enclosing label it does not own.
    // The branch can stay in the plan until the edge is actually taken.
    private val outer = ScalarLabel(0)
    private fun branchTarget(depth: Int, conditional: Boolean = true): ScalarLabel? {
        if (depth !in labels.indices) return if (loopRoot && conditional) outer else null
        return labels[labels.lastIndex - depth]
    }

    // A branch with arguments needs its own row for the taken-edge transfer.
    private fun fusedTarget(depth: Int): ScalarLabel? = branchTarget(depth)?.takeIf { it.arity == 0 }

    private val rows = mutableListOf<ScalarRow>()
    private val labels = ArrayDeque<ScalarLabel>()
    private var instructions = 0
    private var height = root.parameters
    private var peak = height
    private var recursive = false
    private var loop = loopRoot
    private var earlyReturn = false
    private var project = false
    private var usesMemory = false
    private val tables = mutableListOf<List<ScalarLabel>>()
    private var targets = 0

    fun build(): ScalarGraph? {
        if (!body(root)) return null
        cursor?.at(root, root.body.size)
        if (usesMemory && !module.firstMemoryIs32Bit()) return null
        if (height != root.results || peak < 1 && !dispatchCalls || locals + peak > MAX_REGISTERS) return null
        if (!loopRoot && root.results == 1) emit(root, root.body.size, ScalarOp.RETURN, left = locals, cost = 0)
        else emit(root, root.body.size, ScalarOp.END, cost = 0)
        val graph = ScalarGraph(
            rows, tables, targets, outer, root, locals, retained, peak, instructions, usesMemory, recursive, domain, loop,
        )
        val result = if (project) graph.terminalProjection() ?: return null else graph
        result.buildSsa()
        return result
    }

    // Consume a shift only if the two operators are adjacent in the
    // same input block, with no intermediate local write or branch.
    private fun joinExtraction(scope: ScalarScope, pc: Int, dest: Int, left: Int, mask: Int, cost: Int): Boolean {
        val shift = rows.lastOrNull() ?: return false
        val length = shift.cost
        if (shift.scope !== scope || shift.pc + length != pc ||
            shift.operation != (0x76 or ScalarOp.IMMEDIATE) ||
            left < locals || shift.destination != left
        ) return false
        val input = ((shift.right and 31) shl 8) or shift.left
        rows[rows.lastIndex] = ScalarRow(
            shift.scope, shift.pc, shift.height, ScalarOp.EXTRACT, dest, input, mask, null, length + cost,
        )
        return true
    }

    private fun emit(
        scope: ScalarScope,
        pc: Int,
        op: Int,
        dest: Int = 0,
        left: Int = 0,
        right: Int = 0,
        target: ScalarLabel? = null,
        cost: Int = 1,
    ) {
        if (foldExtraction && op == (0x71 or ScalarOp.IMMEDIATE) &&
            joinExtraction(scope, pc, dest, left, right, cost)
        ) return
        rows += ScalarRow(scope, pc, height, op, dest, left, right, target, cost)
    }

    private fun body(scope: ScalarScope): Boolean {
        val body = scope.body
        cursor?.at(scope, -1)
        if (labels.size >= MAX_NESTING || body.size > MAX_INSTRUCTIONS - instructions) return false
        instructions += body.size
        val isLoop = scope.kind == ControlKind.Loop
        val label = ScalarLabel(scope.labelArity, scope.base, if (isLoop) rows.size else -1)
        labels.addLast(label)
        var pc = 0
        while (pc < body.size) {
            cursor?.at(scope, pc)
            if (height > MAX_REGISTERS - locals) return false
            val top = locals + height
            val available = height - scope.base
            if ((terminalExits || references && loopRoot) && body[pc] === Instr.Return && pc == body.lastIndex) {
                // A region cannot return the enclosing frame. Publish the entire unpaid tuple.
                if (terminalExits && !dispatchCalls) project = true
                resume(scope, pc)
                break
            }
            if (references) {
                val op = body[pc]
                val arity = when (op) {
                    is Instr.RefNull -> 0
                    is Instr.RefCast -> if (op.descriptor) -1 else 1
                    Instr.RefIsNull, is Instr.RefTest, is Instr.StructGet, Instr.ArrayLen -> 1
                    is Instr.ArrayGet -> 2
                    else -> -1
                }
                if (arity >= 0) {
                    if (available < arity) return false
                    emit(scope, pc, ScalarOp.REFERENCE, top - arity, arity)
                    height += 1 - arity
                } else if (op is Instr.CallRef) {
                    if (op.tail || !invoke(scope, pc, module.functionTypeByTypeIndex(op.typeIndex), 1)) return false
                }
                if (arity >= 0 || op is Instr.CallRef) {
                    peak = maxOf(peak, height)
                    pc++
                    continue
                }
            }
            val first = scope[pc]
            if (first.needsRuntime) return false
            val inputLocal = if (first.opcode == 0x20 && first.isProducer()) first.immediate else null
            val operation = if (inputLocal == null) first else scope[pc + 1]
            if (inputLocal != null && operation.opcode == 0x21) {
                val destination = operation.immediate
                if (destination !in 0 until locals) return false
                val count = copyLength(scope, pc, inputLocal, destination)
                peak = maxOf(peak, height + 1)
                emit(scope, pc, ScalarOp.MOVE, destination, inputLocal, cost = count)
                pc += count
                continue
            }
            if (operation.opcode in 0x28..0x35) {
                val n = planLoad(scope, pc, operation, inputLocal)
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
            when (first.opcode) {
                0x01, 0x1A -> {
                    val count = if (first.opcode == 0x1A) first.immediate else 0
                    if (count !in 0..available) return false
                    emit(scope, pc, ScalarOp.SKIP)
                    height -= count
                }
                in 0x42..0x44 -> {
                    domain = domain.include(if (first.opcode == 0x42) ValType.I64 else ValType.F64)
                    val bits = when (val literal = body[pc]) {
                        is Instr.I64Const -> literal.value
                        is Instr.F64Const -> literal.value.toRawBits()
                        else -> first.immediate.toLong()
                    }
                    emit(scope, pc, ScalarOp.CONST, top, bits.toInt(), (bits ushr 32).toInt())
                    height++
                }
                0xFD -> {
                    val ins = body[pc] as Instr.Simd
                    val memory = ins is Instr.Simd.Memory
                    if (ins is Instr.Simd.Memory) {
                        if (ins.memoryIndex != 0 || ins.offset > Int.MAX_VALUE.toULong()) return false
                        usesMemory = true
                    }
                    val arity = ins.operation.inputs.size + if (memory) 1 else 0
                    if (available < arity) return false
                    domain = domain.include(ValType.V128)
                    val op = if (memory) ScalarOp.SIMD_MEMORY else ScalarOp.SIMD
                    emit(scope, pc, op, top - arity)
                    height -= arity
                    if (ins.operation.result != null) height++
                }
                0x21, 0x22 -> {
                    if (first.immediate !in 0 until locals || available < 1) return false
                    emit(scope, pc, ScalarOp.MOVE, first.immediate, top - 1)
                    if (first.opcode == 0x21) height--
                }
                0x23, 0x24 -> {
                    val type = module.globalType(first.immediate).type
                    val tag = type.registerTag
                    if (tag == Scalar.NONE) return false
                    domain = domain.include(type)
                    if (first.opcode == 0x23) {
                        emit(scope, pc, ScalarOp.GLOBAL_GET, top, first.immediate, tag.toInt())
                        height++
                    } else {
                        if (available < 1) return false
                        emit(scope, pc, ScalarOp.GLOBAL_SET, top - 1, first.immediate, tag.toInt())
                        height--
                    }
                }
                in 0x36..0x3E -> {
                    if (available < 2 || first.memoryIndex != 0 || first.offset > Int.MAX_VALUE.toULong()) return false
                    domain = domain.include(checkNotNull(scalarAccess(first.opcode)).type)
                    usesMemory = true
                    emit(scope, pc, ScalarOp.STORE, top - 2, first.opcode, first.offset.toInt())
                    height -= 2
                }
                0x1B, 0x1C -> {
                    if (available < 3) return false
                    emit(scope, pc, ScalarOp.SELECT, top - 3)
                    height -= 2
                }
                0x0E -> {
                    if (available == 0 || pc != body.lastIndex) return false
                    val table = body[pc] as Instr.BrTable
                    if (table.rawTargets.size >= MAX_INSTRUCTIONS - targets) return false
                    val choices = mutableListOf<ScalarLabel>()
                    for (depth in table.rawTargets + table.defaultTarget) {
                        if (depth !in labels.indices) return false
                        val label = labels[labels.lastIndex - depth]
                        if (available - 1 < label.arity) return false
                        choices += label
                    }
                    targets += choices.size
                    val copies = choices.any { it.needsTransfer(height - 1) }
                    val op = if (copies) ScalarOp.TABLE or ScalarOp.TRANSFER else ScalarOp.TABLE
                    emit(scope, pc, op, left = top - 1, right = tables.size)
                    tables += choices
                    height = scope.base + scope.results
                }
                0x10, 0x11 -> {
                    if (dispatchCalls || terminalExits) {
                        if (terminalExits && !dispatchCalls) project = true
                        val indirect = first.opcode == 0x11
                        val type = if (indirect) module.functionTypeByTypeIndex(first.immediate)
                        else module.functionType(first.immediate)
                        if (!invoke(scope, pc, type, if (indirect) 1 else 0)) return false
                    } else if (first.opcode == 0x11) return false
                    else if (first.immediate != function && scope === root && earlyReturn) {
                        // The prefix can complete the function. Keep the remaining path in the
                        // interpreter, including the checkpoint and charge for this call.
                        emit(scope, pc, ScalarOp.RESUME, cost = 0)
                        instructions -= body.size - pc
                        height = root.results
                        break
                    } else {
                        if (!canRecurse || first.immediate != function || available < parameters) return false
                        recursive = true
                        emit(scope, pc, ScalarOp.CALL, top - parameters)
                        height += 1 - parameters
                    }
                }
                0x0C, 0x0D -> {
                    val conditional = first.opcode == 0x0D
                    if (!conditional && terminalExits && first.immediate >= labels.size && pc == body.lastIndex) {
                        // Only the dispatcher knows the arity and base of the outer label.
                        if (!dispatchCalls) project = true
                        resume(scope, pc)
                        break
                    }
                    val target = branchTarget(first.immediate, conditional) ?: return false
                    if (!conditional && pc != body.lastIndex) return false
                    val argsTop = if (conditional) height - 1 else height
                    if (argsTop - scope.base < target.arity) return false
                    val copy = target.transfer(locals, argsTop)
                    if (!conditional || target.arity != 0 || !fuseCondition(scope, target, onTrue = true)) {
                        val op = if (conditional) ScalarOp.IF_TRUE else ScalarOp.JUMP
                        val flags = if (copy == 0) 0 else ScalarOp.TRANSFER
                        emit(scope, pc, op or flags, dest = copy, left = top - 1, target = target)
                    }
                    height = if (conditional) argsTop else scope.base + scope.results
                }
                0x0F -> {
                    if (loopRoot || available < root.results || pc != body.lastIndex) return false
                    if (root.results == 1) {
                        emit(scope, pc, ScalarOp.RETURN, left = top - 1)
                        if (scope !== root) earlyReturn = true
                    } else {
                        val target = labels.first()
                        val copy = target.transfer(locals, height)
                        val flags = if (copy == 0) 0 else ScalarOp.TRANSFER
                        emit(scope, pc, ScalarOp.JUMP or flags, dest = copy, target = target)
                    }
                    height = scope.base + scope.results
                }
                in 0x02..0x04 -> {
                    if (!control(scope, pc, body[pc])) return false
                }
                else -> {
                    val numeric = first.numeric ?: return false
                    if (available < numeric.arity) return false
                    if (numeric.i32Arity == 1) {
                        emit(scope, pc, ScalarOp.UNARY, top - 1, right = first.opcode)
                    } else {
                        domain = domain.include(numeric.input).include(numeric.result)
                        val op = if (numeric.mayTrap) ScalarOp.CHECKED else ScalarOp.NUMERIC
                        emit(scope, pc, op, top - numeric.arity, first.opcode, top - 1)
                        height += 1 - numeric.arity
                    }
                }
            }
            peak = maxOf(peak, height)
            pc++
        }
        labels.removeLast()
        if (!isLoop) label.address = rows.size
        return height == scope.base + scope.results
    }

    private fun invoke(scope: ScalarScope, pc: Int, type: FuncType, selector: Int): Boolean {
        val consumed = type.params.size + selector
        if (height - scope.base < consumed) return false
        for (types in listOf(type.params, type.results)) for (t in types) {
            if (!t.representable(references)) return false
            domain = domain.include(t)
        }
        emit(scope, pc, ScalarOp.INVOKE, locals + height - consumed, consumed, type.results.size)
        height += type.results.size - consumed
        return true
    }

    private fun control(parent: ScalarScope, pc: Int, instruction: Instr): Boolean {
        val type = when (instruction) {
            is Instr.Block -> instruction.blockType
            is Instr.Loop -> instruction.blockType
            is Instr.If -> instruction.blockType
            else -> return false
        }
        val signature = module.scalarSignature(type, references) ?: return false
        val params = signature.params.size
        val base = height - params - if (instruction is Instr.If) 1 else 0
        if (base < parent.base || locals + base + signature.results.size > MAX_REGISTERS) return false
        fun child(body: List<Instr>, kind: ControlKind) = ScalarScope(body, parent, pc, kind, base, signature)
        if (instruction is Instr.If) {
            val slowThen = instruction.thenBody.endsInFailure()
            val slowElse = instruction.elseBody.endsInFailure()
            if (slowThen && slowElse) return false
            val otherwise = ScalarLabel(0)
            val exit = ScalarLabel(0)
            if (!fuseCondition(parent, otherwise, onTrue = false)) {
                emit(parent, pc, ScalarOp.IF_FALSE, left = locals + height - 1, target = otherwise)
            }
            height--
            if (!arm(child(instruction.thenBody, ControlKind.If), slowThen)) return false
            if (!slowThen) emit(parent, pc + 1, ScalarOp.JUMP, target = exit, cost = 0)
            otherwise.address = rows.size
            height = base + params
            if (!arm(child(instruction.elseBody, ControlKind.If), slowElse)) return false
            exit.address = rows.size
            return true
        }
        emit(parent, pc, ScalarOp.SKIP)
        return if (instruction is Instr.Block) {
            body(child(instruction.body, ControlKind.Block))
        } else {
            loop = true
            body(child((instruction as Instr.Loop).body, ControlKind.Loop))
        }
    }

    // Keep exception construction, host calls and traps in the interpreter. The if has
    // consumed its condition, but no instruction in the selected arm has been charged.
    private fun arm(scope: ScalarScope, slow: Boolean): Boolean {
        if (!slow) return body(scope)
        resume(scope, 0)
        return true
    }

    private fun resume(scope: ScalarScope, pc: Int) {
        emit(scope, pc, ScalarOp.RESUME, cost = 0)
        // The synthetic end still describes the declared tuple, even if an
        // unconditional exit never pushed its results on the concrete stack.
        height = scope.base + scope.results
        peak = maxOf(peak, height)
    }

    /**
     * A br_if takes a true condition. An if skips its then arm on false.
     * Resume at the original test with its inputs intact on a slow exit.
     */
    private fun fuseCondition(scope: ScalarScope, target: ScalarLabel, onTrue: Boolean): Boolean {
        val row = rows.lastOrNull() ?: return false
        if (row.scope !== scope || row.target != null || row.destination != locals + height - 1) return false
        val branch = if (row.opcode == ScalarOp.UNARY && row.right == 0x45) {
            val op = if (onTrue) ScalarOp.IF_FALSE else ScalarOp.IF_TRUE
            ScalarRow(scope, row.pc, row.height, op, 0, row.destination, 0, target, row.cost + 1)
        } else {
            val predicate = when {
                onTrue && row.opcode.i32Arity() == 2 -> row.opcode
                row.opcode in 0x46..0x47 -> row.opcode xor 1 // eq and ne
                row.opcode in 0x48..0x4f -> row.opcode xor 6 // lt and ge, gt and le
                else -> return false
            }
            val op = predicate or ScalarOp.BRANCH or (row.operation and ScalarOp.IMMEDIATE)
            ScalarRow(scope, row.pc, row.height, op, row.destination, row.left, row.right, target, row.cost + 1)
        }
        rows[rows.lastIndex] = branch
        return true
    }

    /** A local address and a local result can both stay in their slots. */
    private fun planLoad(scope: ScalarScope, pc: Int, load: IrInstruction, addressLocal: Int?): Int {
        if (load.memoryIndex != 0 || load.offset > Int.MAX_VALUE.toULong()) return 0
        domain = domain.include(checkNotNull(scalarAccess(load.opcode)).type)
        if (addressLocal == null && height == scope.base) return 0
        val length = if (addressLocal == null) 1 else 2
        val consumer = scope[pc + length]
        val set = if (consumer.opcode == 0x21) consumer.immediate else null
        if (set != null && set !in 0 until locals) return 0
        val cost = if (set == null) length else length + 1
        val at = if (addressLocal == null) height - 1 else height
        usesMemory = true
        peak = maxOf(peak, at + 1)
        val address = addressLocal ?: (locals + at)
        emit(
            scope, pc, ScalarOp.LOAD, set ?: (locals + at),
            (address shl 8) or load.opcode, load.offset.toInt(), cost = cost,
        )
        height = if (set == null) at + 1 else at
        return cost
    }

    private fun IrInstruction.isProducer(): Boolean =
        opcode == 0x41 || (opcode == 0x20 && immediate in 0 until locals)

    private fun IrInstruction.isBinary(): Boolean = pureI32Arity == 2

    // After a local copy both registers name the same value. Avoid allocating graph
    // rows for adjacent copies between them. The whole run has one transient operand.
    private fun copyLength(scope: ScalarScope, pc: Int, source: Int, destination: Int): Int {
        var next = pc + 2
        while (next < scope.body.lastIndex) {
            val read = scope[next]
            if (read.opcode != 0x20 || read.immediate != source && read.immediate != destination) break
            val write = scope[next + 1]
            if (write.opcode != 0x21 || write.immediate != source && write.immediate != destination) break
            next += 2
        }
        return next - pc
    }

    // When two constants differ in one bit, setting that bit maps exactly
    // those two patterns to their union. This also handles the sign bit.
    // The local is only read, so both comparisons observe the same value.
    private fun comparePair(scope: ScalarScope, pc: Int, local: Int, value: Int, opcode: Int): Boolean {
        if (scope[pc + 5].opcode != opcode) return false
        val combine = if (opcode == 0x46) 0x72 else 0x71 // eq + or, ne + and
        if (scope[pc + 6].opcode != combine) return false
        val other = scope[pc + 3]
        if (other.opcode != 0x20 || other.immediate != local) return false
        val constant = scope[pc + 4]
        if (constant.opcode != 0x41) return false
        val second = constant.immediate
        val mask = value xor second
        if (mask.countOneBits() != 1) return false
        peak = maxOf(peak, height + 3)
        val out = locals + height
        val input = (mask.countTrailingZeroBits() shl 8) or local
        val op = if (opcode == 0x46) ScalarOp.MATCH else ScalarOp.MATCH or ScalarOp.INVERT
        emit(scope, pc, op, out, input, value or second, cost = 7)
        height++
        return true
    }

    /** Fuse adjacent producers and eligible local reads below pure operands. */
    private fun expression(scope: ScalarScope, pc: Int): Int {
        val body = scope.body
        val first = scope[pc]
        val next = scope[pc + 1]
        if (first.opcode == 0x20) {
            val inverted = next.opcode == 0x45
            val branch = if (inverted) scope[pc + 2] else next
            val target = if (branch.opcode == 0x0D) fusedTarget(branch.immediate) else null
            if (target != null) {
                val op = if (inverted) ScalarOp.IF_FALSE else ScalarOp.IF_TRUE
                // A slow exit replays local.get and the optional eqz. Neither
                // can trap or modify a local, and the original peak still counts.
                val length = if (inverted) 3 else 2
                peak = maxOf(peak, height + 1)
                emit(scope, pc, op, left = first.immediate, target = target, cost = length)
                return length
            }
        }
        if (first.opcode == 0x20 && scope.kind == ControlKind.Function && root.results == 1 && pc == body.lastIndex) {
            // A final local.get can return its value directly.
            emit(scope, pc, ScalarOp.RETURN, left = first.immediate)
            peak = maxOf(peak, ++height)
            return 1
        }
        // Zero, one or two producers may be adjacent to a binary operator.
        // Consume any missing inputs from the existing operand slots.
        val producers = when {
            first.isBinary() -> 0
            first.opcode == 0x20 && next.isProducer() && scope[pc + 2].isBinary() -> 2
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
        val consumer = scope[pc + length]
        val set = if (consumer.opcode == 0x21) consumer.immediate else null
        if (set != null && set !in 0 until locals) return 0
        val pushes = set == null
        val cost = if (pushes) length else length + 1
        val destination = set ?: out
        if (binary) {
            val left = if (producers == 2) first.immediate else out
            val rhs = if (producers > 0) scope[pc + producers - 1] else IrInstruction.Exit
            val right = if (producers > 0) rhs.immediate else out + 1
            val flags = if (rhs.opcode == 0x41) ScalarOp.IMMEDIATE else 0
            val opcode = scope[pc + producers].opcode
            if (producers == 2 && rhs.opcode == 0x41 && opcode in 0x46..0x47 &&
                comparePair(scope, pc, left, right, opcode)
            ) return 7
            if (producers == 2 && consumer.opcode == 0x10 && canRecurse &&
                consumer.immediate == function && parameters == 1
            ) {
                // Both inputs are local reads or constants and cannot trap.
                // The only possible exit is at the call with its argument ready.
                height++
                recursive = true
                emit(scope, pc + length, ScalarOp.CALL or flags, out, (opcode shl 8) or left, right, cost = length + 1)
                return length + 1
            }
            // Keep a recursive caller’s final arithmetic and explicit return
            // together. Neither operation can suspend or trap.
            // Retain the pre-fusion operand peak and charge both operations.
            if (recursive && consumer.opcode == 0x0F && pc + length == body.lastIndex) {
                emit(scope, pc, ScalarOp.RETURN or flags, opcode, left, right, cost = cost + 1)
                height = scope.base + scope.results
                return length + 1
            }
            emit(scope, pc, opcode or flags, destination, left, right, cost = cost)
        } else if (first.opcode == 0x41) {
            emit(scope, pc, ScalarOp.CONST, destination, first.immediate, cost = cost)
        } else {
            emit(scope, pc, ScalarOp.MOVE, destination, first.immediate, cost = cost)
        }
        height += (if (pushes) 1 else 0) - consumed
        return cost
    }
}

package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.InstructionState
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator
import io.heapy.kwasm.binary.scalarAccess

/** Mixed programs borrow the validator's types only at observable exits. */
internal fun ScalarGraph.recordOperandTypes(module: Module, functionIndex: Int) {
    val exits = rows.filter { it.recovery != null }
    if (exits.isEmpty()) return
    val positions = exits.map { sourcePosition(functionIndex, it.scope.body, it.pc) }
    module.visitStackMaps(positions) { index, map ->
        if (!map.reachable) return@visitStackMaps
        val row = exits[index]
        val bytes = checkNotNull(row.recovery)
        val start = map.operands.size - row.height
        for (i in 0 until row.height) {
            val type = checkNotNull(map.operands[start + i])
            bytes[row.height + i] = type.registerTag
        }
    }
}

/** Cross-check slot lowering against the validator before a checked build admits this plan. */
internal fun RegisterPlan.verifyStackMaps(module: Module, functionIndex: Int) {
    check(!vectors || mixed && !directCall)
    if (globalCount != 0) verifyGlobals(module)
    if (accumulatorTransfers != 0 || superinstructions != 0) verifyChains()
    val positions = sites.indices.map { row -> sourcePosition(functionIndex, scopes[row].body, sites[row].pc) }
    module.visitStackMaps(positions) { row, map ->
        if (row == 0) {
            check(map.locals.size == locals && map.locals.indices.all {
                val tag = map.locals[it].registerTag
                if (retained != null && it in retained) !recursive && tag == Scalar.NONE
                else supports(tag) && map.isInitialized(it)
            }) { "invalid local slots for function $functionIndex" }
        }
        // A synthetic end row after an unconditional transfer can have a polymorphic stack.
        if (!map.reachable) return@visitStackMaps
        val site = sites[row]
        check(site.offset in 0..site.after && site.after <= frameCost) { "invalid source cost at row $row" }
        var scope = scopes[row]
        var pc = site.pc
        var index = map.controls.lastIndex
        // A standalone loop can start above unrelated operands, including references.
        val base = map.controls[index].height - scope.base
        while (true) {
            check(index >= 0) { "missing enclosing control at row $row of function $functionIndex" }
            val control = map.controls[index]
            check(control.position == sourcePosition(functionIndex, scope.body, pc) &&
                control.height == base + scope.base && control.isLoop == (scope.kind == ControlKind.Loop) &&
                control.parameterCount == scope.parameters && control.resultCount == scope.results &&
                control.labelTypes == (if (control.isLoop) scope.signature.params else scope.signature.results) &&
                control.labelTypes.all { supports(it.registerTag) }
            ) { "invalid control at row $row of function $functionIndex" }
            pc = scope.enteredAt + 1
            scope = scope.parent ?: break
            index--
        }
        check(scope.kind == ControlKind.Loop || (scope.kind == ControlKind.Function && index == 0 && base == 0)) {
            "invalid plan root at row $row of function $functionIndex"
        }
        check(base >= 0 && site.height in 0..peak &&
            map.operands.size == base + site.height &&
            (base until map.operands.size).all {
                val tag = map.operands[it]?.registerTag ?: Scalar.NONE
                supports(tag)
            }
        ) { "invalid operands at row $row of function $functionIndex" }
        if (vectors) verifyVector(row, map)
        verifyTransfers(row, map, index, base)
        if (site.recovery < 0) {
            if (site.height != 0 && canPublish(row)) {
                check(!mixed && locals + site.height <= globalBase) { "missing recovery map at row $row" }
            }
        } else {
            val bytes = mapBytes(site.height)
            check(site.recovery >= sites.size * RegisterOp.WIDTH && site.recovery + (bytes + 3) / 4 <= code.size - globalCount)
            for (i in 0 until site.height) {
                val reg = operand(site, i)
                check(reg < globalBase && (reg < locals || reg == locals + i || isEntryConstant(reg))) {
                    "invalid recovery register at row $row, operand $i"
                }
                val type = checkNotNull(map.operands[base + i])
                check(type.registerTag == operandTag(site, i) && (reg >= locals || map.locals[reg] == type)) {
                    "invalid recovery type at row $row, operand $i"
                }
            }
        }
    }
}

private fun RegisterPlan.supports(tag: Byte): Boolean = when (tag) {
    Scalar.I32 -> true
    Scalar.I64, Scalar.F32, Scalar.F64 -> mixed
    Scalar.V128 -> vectors
    else -> false
}

private fun RegisterPlan.verifyVector(row: Int, map: InstructionState) {
    val pos = row * RegisterOp.WIDTH
    val codeWord = code[pos]
    val op = codeWord and 255
    if (op == RegisterOp.VECTOR_KERNEL) {
        verifyVectorKernel(row, map)
        return
    }
    if (op == RegisterOp.LOAD_VECTOR) {
        verifyVectorLoad(row, map)
        return
    }
    if (op !in ScalarOp.SIMD..RegisterOp.V128_STORE) return
    val site = sites[row]
    val ins = scopes[row].body[site.pc] as Instr.Simd
    val inputs = ins.operation.inputs
    val memory = ins is Instr.Simd.Memory
    val count = inputs.size + if (memory) 1 else 0
    check(count <= site.height && site.after == site.offset + 1)
    val dest = codeWord ushr RegisterOp.PAYLOAD_SHIFT
    // A following local.set / local.tee can coalesce the result into that local.
    check(dest < globalBase && (dest == locals + site.height - count ||
        dest < locals && map.locals[dest] == ins.operation.result))
    val slots = code[pos + 1]
    check(slots ushr (8 * count) == 0)
    for (i in 0 until count) {
        val slot = (slots ushr (8 * i)) and 255
        val type = if (!memory) inputs[i] else if (i == 0) ValType.I32 else inputs[i - 1]
        check(map.operands[map.operands.size - count + i] == type)
        check(slot < globalBase && (slot >= locals || map.locals[slot] == type))
        if (memory) check(slot == operand(site, site.height - count + i))
    }
    val sub = ins.operation.subOpcode
    if (ins is Instr.Simd.Memory) {
        check(usesMemory && ins.memoryIndex == 0 && code[pos + 2].toULong() == ins.offset)
        check(op == when (sub) {
            0 -> RegisterOp.V128_LOAD
            11 -> RegisterOp.V128_STORE
            else -> ScalarOp.SIMD_MEMORY
        })
    } else check(op == ScalarOp.SIMD && code[pos + 2] == sub)
}

private fun RegisterPlan.verifyVectorKernel(row: Int, map: InstructionState) {
    val pos = row * RegisterOp.WIDTH
    val binding = checkNotNull(kernels)[code[pos] ushr RegisterOp.PAYLOAD_SHIFT]
    val spec = binding.spec
    val site = sites[row]
    val body = scopes[row].body
    val pointer = code[pos + 1]
    check(usesMemory && site.height >= 2)
    check(pointer in 0 until locals && map.locals[pointer] === ValType.I32)
    check(operand(site, site.height - 2) == pointer)
    if (spec !is VectorFill) check(operand(site, site.height - 1) == pointer)
    fun checkAccess(delta: Int, op: Int, offset: Int) {
        val access = body[site.pc + delta] as Instr.Simd.Memory
        check(access.operation.subOpcode == op && access.memoryIndex == 0 && access.offset == offset.toULong())
    }
    when (spec) {
        is VectorKernelSpec -> {
            check(site.after == site.offset + 5)
            check((body[site.pc + 1] as Instr.LocalGet).index == pointer)
            check((body[site.pc + 3] as Instr.Simd).operation === spec.operation)
            checkAccess(0, 0, spec.left)
            checkAccess(2, 0, spec.right)
            checkAccess(4, 11, spec.output)
        }
        is VectorCopy -> {
            check(site.after == site.offset + 2)
            checkAccess(0, 0, spec.source)
            checkAccess(1, 11, spec.output)
        }
        is VectorFill -> {
            check(site.after == site.offset + 1)
            check(body[site.pc - 1] == Instr.Simd.Constant(spec.low, spec.high))
            checkAccess(0, 11, spec.output)
        }
    }
    check(code[pos + 2] == spec.displacement)
    if (binding is VectorBinding.Loop) {
        val loop = binding.region
        check(loop.pointer == pointer && loop.prefix + 2 == site.height && site.pc == 2)
        check(loop.headerOffset + site.pc == site.offset && loop.cost == body.size)
        check(loop.pointerName < 0 && loop.nextName > 0)
        check(loop.immediate || loop.limit != pointer && map.locals[loop.limit] === ValType.I32)
    }
}

private fun RegisterPlan.verifyVectorLoad(row: Int, map: InstructionState) {
    val site = sites[row]
    val body = scopes[row].body
    val load = body[site.pc] as Instr.Simd.Memory
    val consumer = (body[site.pc + 1] as Instr.Simd).operation
    val pos = row * RegisterOp.WIDTH
    val packed = code[pos + 1]
    val payload = code[pos] ushr RegisterOp.PAYLOAD_SHIFT
    val count = consumer.inputs.size
    check(usesMemory && load.operation.subOpcode == 0 && load.memoryIndex == 0 && code[pos + 2].toULong() == load.offset)
    check(count in 1..3 && count <= site.height && site.after == site.offset + 2)
    check(payload ushr 8 == consumer.subOpcode && consumer.result === ValType.V128 && consumer.inputs.all { it === ValType.V128 })
    check(map.operands.last() === ValType.I32 && packed and 255 == operand(site, site.height - 1))
    val destination = payload and 255
    check(destination < globalBase && (destination == locals + site.height - count ||
        destination < locals && map.locals[destination] === ValType.V128))
    check(packed ushr (8 * count) == 0)
    for (i in 1 until count) {
        val depth = count - i
        check(map.operands[map.operands.lastIndex - depth] === ValType.V128)
        check((packed ushr (8 * i)) and 255 == operand(site, site.height - 1 - depth))
    }
}

/** Global slots can only be accessed by copies of the corresponding source instruction. */
private fun RegisterPlan.verifyGlobals(module: Module) {
    check(!recursive && globalCount in 1..MAX_REGISTERS && globalBase >= locals + peak && stride <= MAX_REGISTERS)
    check(code.size >= sites.size * RegisterOp.WIDTH + globalCount)
    for (slot in locals + peak until globalBase) check(isEntryConstant(slot))
    check(!isEntryConstant(globalBase))
    val writes = BooleanArray(globalCount)
    val seen = BooleanArray(globalCount)
    for (row in sites.indices) {
        val pos = row * RegisterOp.WIDTH
        val word = code[pos]
        if (word and 255 != ScalarOp.MOVE) continue
        val from = code[pos + 1]
        val to = word ushr RegisterOp.PAYLOAD_SHIFT
        if (from < globalBase && to < globalBase) continue
        check(from in 0 until stride && to in 0 until stride && minOf(from, to) < globalBase)
        val index = maxOf(from, to) - globalBase
        seen[index] = true
        val binding = global(index)
        val instruction = scopes[row].body[sites[row].pc]
        if (to >= globalBase) {
            check(instruction is Instr.GlobalSet && instruction.index == binding.index)
            writes[index] = true
        } else check(instruction is Instr.GlobalGet && instruction.index == binding.index)
    }
    val distinct = mutableSetOf<Int>()
    for (i in 0 until globalCount) {
        val binding = global(i)
        check(seen[i] && distinct.add(binding.index) && writes[i] == binding.written)
        val type = module.globalType(binding.index)
        check(supports(type.type.registerTag))
        if (binding.written) check(!directCall && type.mutability == Mutability.VAR)
    }
}

/** Check the final encoding, independently of SSA names and pre-relocation label addresses. */
private fun RegisterPlan.verifyChains() {
    val entry = BooleanArray(sites.size)
    fun mark(target: Int) {
        if (target in sites.indices) entry[target] = true
    }
    for (row in sites.indices) {
        val pos = row * RegisterOp.WIDTH
        val word = code[pos]
        val b = code[pos + 2]
        when (word and 255) {
            ScalarOp.JUMP, ScalarOp.IF_TRUE, ScalarOp.IF_FALSE -> mark(b)
            ScalarOp.TABLE -> for (i in 0..(word shr RegisterOp.PAYLOAD_SHIFT)) mark(RegisterTarget(code[b + i]).row)
            ScalarOp.RETURN -> Unit
            RegisterOp.STEP, RegisterOp.COPY_BACK -> mark(code[pos + 1] ushr 8)
            else -> if (word and ScalarOp.BRANCH != 0) mark(code[pos + 1] ushr 8)
        }
    }
    var pending: ValType? = null
    var writes = 0
    var pairs = 0
    for (row in sites.indices) {
        val pos = row * RegisterOp.WIDTH
        val word = code[pos]
        val op = word and 255
        val a = code[pos + 1]
        val b = code[pos + 2]
        var consumed = false
        fun input(slot: Int, type: ValType) {
            if (slot == RegisterOp.ACC) {
                check(type == pending && !entry[row] && scopes[row - 1] === scopes[row]) {
                    "invalid accumulator input at row $row"
                }
                consumed = true
            } else check(slot in 0 until globalBase) { "invalid chain operand at row $row" }
        }
        fun operator(opcode: Int, wide: Boolean): Instr.Numeric {
            val numeric = checkNotNull(numericOperator(opcode))
            check(!numeric.mayTrap && if (wide) mixed && numeric.i32Arity == 0 else numeric.i32Arity == 2) {
                "invalid chain opcode at row $row"
            }
            return numeric
        }
        val result = when {
            op == RegisterOp.PAIR_I32 || op == RegisterOp.CHAIN_WIDE -> {
                pairs++
                val wide = op == RegisterOp.CHAIN_WIDE
                val first = operator(a ushr 24, wide)
                val second = operator(word ushr (RegisterOp.PAYLOAD_SHIFT + 8), wide)
                check(first.result == second.input && (second.arity == 2 || word and RegisterOp.REVERSE == 0))
                val y = (a ushr 8) and 255
                val z = (a ushr 16) and 255
                input(a and 255, first.input)
                if (wide || y != RegisterOp.LITERAL) input(y, first.input)
                if (wide || z != RegisterOp.LITERAL) check(z < globalBase)
                if (wide && b != 0) {
                    val third = operator((b ushr 8) and 0xffff, wide = true)
                    check(b ushr 25 == 0 && second.result == third.input &&
                        (third.arity == 2 || b and RegisterOp.REVERSE_LAST == 0))
                    check(b and 255 < globalBase)
                    third.result
                } else second.result
            }
            op == RegisterOp.LOAD_TREE -> {
                pairs++
                val load = 0x28 + ((word ushr 18) and 15)
                val access = checkNotNull(scalarAccess(load))
                check(usesMemory && load <= 0x35 && a ushr 30 == access.alignment)
                check((a and 255) < globalBase && (a ushr 8) and 255 < globalBase &&
                    (a ushr 16) and 127 < globalBase && (a ushr 23) and 127 < globalBase && (b and 127) < globalBase)
                val loaded = operator(word ushr 24, wide = true)
                val first = operator((b ushr 8) and 255, wide = true)
                val second = operator((b ushr 16) and 255, wide = true)
                val last = b and RegisterOp.TREE_LOAD_LAST != 0
                check(access.type == loaded.input && (loaded.arity == 2 || word and RegisterOp.REVERSE == 0))
                check(first.result == second.input && (second.arity == 2 || word and RegisterOp.TREE_REVERSE_SECOND == 0))
                if (!last) check(second.arity == 2 && loaded.result == second.input)
                if (b ushr 24 == 0) {
                    check(!last && word and RegisterOp.TREE_REVERSE_THIRD == 0)
                    second.result
                } else {
                    val third = operator(b ushr 24, wide = true)
                    check(second.result == third.input && (third.arity == 2 || word and RegisterOp.TREE_REVERSE_THIRD == 0))
                    if (last) check(third.arity == 2 && loaded.result == third.input)
                    third.result
                }
            }
            op in RegisterOp.PAIR_LOAD..RegisterOp.LOAD_WIDE -> {
                pairs++
                val load = a and 255
                val access = checkNotNull(scalarAccess(load))
                check(usesMemory && load in 0x28..0x35 && (a ushr 16) and 255 == access.width)
                check((a ushr 8) and 255 < globalBase)
                if (op != RegisterOp.PAIR_LOAD) {
                    val numeric = operator(word ushr (RegisterOp.PAYLOAD_SHIFT + 8), op == RegisterOp.LOAD_WIDE)
                    check(access.type == numeric.input && (numeric.arity == 2 || word and RegisterOp.REVERSE == 0))
                    val other = a ushr 24
                    check(other < globalBase || op == RegisterOp.LOAD_I32 && other == RegisterOp.LITERAL)
                }
                null
            }
            op == RegisterOp.LOAD_VECTOR || op == RegisterOp.VECTOR_KERNEL -> {
                check(vectors)
                pairs++
                null
            }
            op == RegisterOp.COPY_BACK -> {
                pairs++
                val target = a ushr 8
                val to = b ushr 8
                val from = b and 255
                check(!recursive && target <= row && to < locals && from < globalBase && (a and 255) < globalBase)
                check(retained == null || to !in retained && from !in retained && (a and 255) !in retained)
                val test = word and (RegisterOp.WHEN_NONZERO or RegisterOp.WHEN_ZERO)
                check(test == RegisterOp.WHEN_NONZERO || test == RegisterOp.WHEN_ZERO)
                null
            }
            op == RegisterOp.ACC_WIDE -> {
                val numeric = operator(a ushr 8, wide = true)
                input(a and 255, numeric.input)
                input(b, numeric.input)
                numeric.result
            }
            op == RegisterOp.ACC_I32 -> {
                operator(a ushr 8, wide = false)
                input(a and 255, ValType.I32)
                if (word and ScalarOp.IMMEDIATE == 0) input(b, ValType.I32)
                ValType.I32
            }
            else -> null
        }
        check(pending == null || consumed) { "unused accumulator before row $row" }
        val destination = (word ushr RegisterOp.PAYLOAD_SHIFT) and 255
        if (result != null || op in RegisterOp.PAIR_LOAD..RegisterOp.LOAD_WIDE) {
            check(destination < globalBase || result != null && destination == RegisterOp.ACC)
        }
        pending = if (result != null && destination == RegisterOp.ACC) {
            writes++
            result
        } else null
    }
    check(pending == null && writes == accumulatorTransfers && pairs == superinstructions)
}

private fun RegisterPlan.isEntryConstant(reg: Int): Boolean {
    val row = reg - locals - peak
    return row in sites.indices && sites[row].after == 0 &&
        code[row * RegisterOp.WIDTH] == (ScalarOp.CONST or (reg shl RegisterOp.PAYLOAD_SHIFT))
}

/** Decode the exit conditions used by the VM, including fused branches and table defaults. */
private fun RegisterPlan.canPublish(row: Int): Boolean {
    val pos = row * RegisterOp.WIDTH
    val word = code[pos]
    val a = code[pos + 1]
    val b = code[pos + 2]
    fun exits(target: Int) = target <= row || target >= sites.size
    return when (word and 255) {
        ScalarOp.SIMD_MEMORY, RegisterOp.V128_LOAD, RegisterOp.V128_STORE, RegisterOp.LOAD_VECTOR, RegisterOp.VECTOR_KERNEL,
        ScalarOp.CALL, ScalarOp.LOAD, ScalarOp.STORE, ScalarOp.CHECKED, RegisterOp.LOAD_TREE,
        in RegisterOp.PAIR_LOAD..RegisterOp.LOAD_WIDE -> true
        ScalarOp.END -> a != 0
        RegisterOp.STEP, RegisterOp.COPY_BACK -> true
        ScalarOp.JUMP, ScalarOp.IF_TRUE, ScalarOp.IF_FALSE -> exits(b)
        ScalarOp.TABLE -> (0..(word shr RegisterOp.PAYLOAD_SHIFT)).any { exits(RegisterTarget(code[b + it]).row) }
        ScalarOp.RETURN -> false
        else -> word and ScalarOp.BRANCH != 0 && exits(a ushr 8)
    }
}

/** Reconstruct each taken edge from the validated Wasm label, independently of the planner. */
private fun RegisterPlan.verifyTransfers(row: Int, map: InstructionState, root: Int, base: Int) {
    val site = sites[row]
    // Synthetic jumps over an else arm share the following instruction's PC.
    if (site.offset == site.after) return
    val pos = row * RegisterOp.WIDTH
    val word = code[pos]
    val op = word and 255
    val transfers = word and ScalarOp.TRANSFER != 0
    val b = code[pos + 2]
    fun edge(depth: Int, top: Int, target: Int, bits: Int) {
        if (map.controls.lastIndex - depth < root) {
            check(!transfers && target >= sites.size && code[target * RegisterOp.WIDTH] == ScalarOp.END &&
                code[target * RegisterOp.WIDTH + 1] == row + 1) { "invalid escaping branch at row $row" }
            return
        }
        val label = map.branchTarget(depth)
        check(target in sites.indices && (target <= row) == label.loopCheckpoint) { "invalid branch at row $row" }
        val count = label.arguments.size
        val source = locals + top - count
        val destination = locals + label.stackBase - base
        if (count == 0 || source == destination) {
            check(bits == 0) { "unexpected transfer at row $row" }
        } else {
            val transfer = ScalarTransfer(bits)
            check(source + count <= globalBase && transfer.source == source && transfer.destination == destination &&
                transfer.count == count) { "invalid label arguments at row $row" }
        }
    }
    // Fused conditionals have no label arguments. Their source PC can precede the branch.
    val instruction = scopes[row].body[site.pc]
    if (op == ScalarOp.TABLE) {
        check(instruction is Instr.BrTable)
        val choices = instruction.rawTargets
        check(word shr RegisterOp.PAYLOAD_SHIFT == choices.size)
        for (i in 0..choices.size) {
            val depth = if (i == choices.size) instruction.defaultTarget else choices[i]
            val bits = if (transfers) code[b + choices.size + 1 + i] else 0
            edge(depth, site.height - 1, RegisterTarget(code[b + i]).row, bits)
        }
    } else if (op == ScalarOp.JUMP || op == ScalarOp.IF_TRUE) {
        val bits = if (transfers) code[pos + 1] ushr 8 else 0
        when (instruction) {
            is Instr.Br -> edge(instruction.depth, site.height, b, bits)
            is Instr.BrIf -> edge(instruction.depth, site.height - 1, b, bits)
            Instr.Return -> edge(map.controls.lastIndex, site.height, b, bits)
            else -> check(!transfers)
        }
    }
}

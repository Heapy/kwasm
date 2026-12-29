package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.isValueSubtype
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator
import io.heapy.kwasm.binary.scalarAccess

/** Name physical writes after ScalarSsa coalescing. A block always reads a pruned parameter or its own definition. */
internal class BlockValues(
    private val module: Module,
    index: Int,
    private val locals: List<ValType>,
    val stack: List<ValType>,
    private val constants: List<ScalarRow>,
    peak: Int,
) {
    val inputs = (locals + stack).mapIndexed { slot, type -> SsaValue(-1 - index * MAX_REGISTERS - slot, slot, type) }
    val live = BooleanArray(inputs.size)
    val parameters: List<SsaValue> get() = inputs.filter { live[it.slot] }
    private val slots = arrayOfNulls<SsaValue>(locals.size + peak).also { inputs.toTypedArray().copyInto(it) }
    val instructions = mutableListOf<SsaInstruction>()
    var cost = 0

    fun demand(value: SsaValue): Boolean {
        if (value.name >= 0 || live[value.slot]) return false
        live[value.slot] = true
        return true
    }

    private val ScalarRow.bits: Long get() = left.toUInt().toLong() or (right.toLong() shl 32)

    fun output(slot: Int, expected: ValType): SsaValue {
        if (slot >= slots.size) return SsaValue(0, -1, expected, constants[slot - slots.size].bits)
        val current = checkNotNull(slots[slot]) { "undefined slot $slot, expected $expected" }
        check(current.type == expected || module.isValueSubtype(current.type, expected)) { "slot $slot is ${current.type}, expected $expected" }
        return current
    }

    private fun read(slot: Int, type: ValType = ValType.I32): SsaValue = output(slot, type).also(::demand)

    fun append(
        index: Int, row: ScalarRow, stack: List<ValType>, next: List<ValType>?, backedge: Boolean, root: ScalarScope,
    ) {
        val dest = row.destination
        val op = row.opcode
        val at = row.position()
        val left = row.left
        val right = row.right
        val exits = backedge || op == ScalarOp.LOAD || op == ScalarOp.STORE || op == ScalarOp.CHECKED ||
            op == ScalarOp.REFERENCE || op == ScalarOp.INVOKE || op == ScalarOp.SIMD_MEMORY || op == ScalarOp.RESUME
        if (exits || op == ScalarOp.END && root.kind == ControlKind.Loop) {
            for (i in locals.indices) read(i, locals[i])
        }
        // Capture every operand before overwriting a tee destination, including aliases to immutable constants.
        val recovery = if (!exits) null else stack.mapIndexed { i, t ->
            read(row.recovery?.get(i)?.toInt()?.and(255) ?: (locals.size + i), t)
        }
        fun define(slot: Int, type: ValType): SsaValue {
            if (slot < locals.size) check(type == locals[slot])
            val value = SsaValue(1 + index * MAX_REGISTERS + slot, slot, type)
            slots[slot] = value
            return value
        }
        fun resultType(): ValType = if (dest < locals.size) locals[dest] else checkNotNull(next)[dest - locals.size]
        fun emit(
            kind: SsaOp, opcode: Int = 0, inputs: List<SsaValue> = emptyList(), result: ValType? = null,
            immediate: Long = 0, outputs: List<SsaValue> = if (result == null) emptyList() else listOf(define(dest, result)),
            table: Int? = null, reference: Instr? = null,
        ) {
            val effect = when (kind) {
                SsaOp.Call -> SsaEffect.Call
                SsaOp.Load -> SsaEffect.CheckedRead
                SsaOp.Store -> SsaEffect.CheckedWrite
                SsaOp.GlobalRead -> if (module.globalType(left).mutability == Mutability.CONST) SsaEffect.Pure
                    else SsaEffect.MutableRead
                SsaOp.GlobalWrite -> SsaEffect.Write
                SsaOp.Reference -> module.referenceEffect(checkNotNull(reference))
                SsaOp.Numeric -> if (op == ScalarOp.CHECKED) SsaEffect.Checked else SsaEffect.Pure
                SsaOp.Simd -> when {
                    op != ScalarOp.SIMD_MEMORY -> SsaEffect.Pure
                    result == null -> SsaEffect.CheckedWrite
                    else -> SsaEffect.CheckedRead
                }
                SsaOp.Jump, SsaOp.Branch, SsaOp.Table, SsaOp.Return, SsaOp.Resume -> SsaEffect.Control
                else -> SsaEffect.Pure
            }
            instructions += SsaInstruction(kind, opcode, immediate, inputs, outputs, at, cost, row.cost, recovery,
                table, reference, effect)
        }
        fun binary() = listOf(read(left), if (row.operation and ScalarOp.IMMEDIATE == 0) read(right)
            else SsaValue(0, -1, ValType.I32, right.toLong()))
        when (op) {
            ScalarOp.MOVE -> {
                val type = resultType()
                emit(SsaOp.Copy, inputs = listOf(read(left, type)), result = type)
            }
            ScalarOp.CONST -> emit(SsaOp.Constant, result = resultType(), immediate = row.bits)
            ScalarOp.GLOBAL_GET -> emit(SsaOp.GlobalRead, result = resultType(), immediate = left.toLong())
            ScalarOp.GLOBAL_SET -> emit(SsaOp.GlobalWrite, inputs = listOf(read(dest, stack.last())), immediate = left.toLong())
            ScalarOp.SELECT -> {
                val type = resultType()
                emit(SsaOp.Select, inputs = listOf(read(left and 255, type), read(left ushr 8, type), read(right)), result = type)
            }
            ScalarOp.UNARY -> emit(SsaOp.Numeric, right, listOf(read(left)), ValType.I32)
            ScalarOp.MATCH -> {
                val comparison = if (row.operation and ScalarOp.INVERT == 0) 0x46 else 0x47
                emit(SsaOp.Match, comparison, listOf(read(left and 255)), ValType.I32,
                    (right.toUInt().toLong() shl 32) or (left ushr 8).toLong())
            }
            ScalarOp.NUMERIC, ScalarOp.CHECKED -> {
                val numeric = checkNotNull(numericOperator(left ushr 8))
                val args = List(numeric.arity) { read(if (it == 0) left and 255 else right, numeric.input) }
                emit(SsaOp.Numeric, numeric.opcode, args, numeric.result)
            }
            ScalarOp.LOAD, ScalarOp.STORE -> {
                val code = left and 255
                val access = checkNotNull(scalarAccess(code))
                val address = read(left ushr 8)
                if (op == ScalarOp.LOAD) emit(SsaOp.Load, code, listOf(address), access.type, right.toLong())
                else emit(SsaOp.Store, code, listOf(address, read(dest, access.type)), immediate = right.toLong())
            }
            ScalarOp.SIMD, ScalarOp.SIMD_MEMORY -> {
                val ins = row.simd
                val types = if (ins is Instr.Simd.Memory) listOf(ValType.I32) + ins.operation.inputs else ins.operation.inputs
                val args = types.mapIndexed { i, type -> read(when (i) { 0 -> left; 1 -> right; else -> row.third }, type) }
                emit(SsaOp.Simd, ins.operation.subOpcode, args, ins.operation.result)
            }
            ScalarOp.JUMP -> emit(SsaOp.Jump)
            ScalarOp.IF_TRUE, ScalarOp.IF_FALSE -> emit(SsaOp.Branch, if (op == ScalarOp.IF_TRUE) 0x0d else 0x45, listOf(read(left)))
            ScalarOp.TABLE -> emit(SsaOp.Table, inputs = listOf(read(left)))
            ScalarOp.REFERENCE -> {
                val ins = row.scope.body[row.pc]
                emit(SsaOp.Reference, ins.opcode, checkNotNull(recovery).takeLast(left), resultType(), reference = ins)
            }
            ScalarOp.INVOKE -> {
                val call = row.scope.body[row.pc]
                val callee = when (call) {
                    is Instr.Call -> call.funcIndex
                    is Instr.CallRef -> call.typeIndex
                    else -> (call as Instr.CallIndirect).typeIndex
                }
                val args = checkNotNull(recovery).takeLast(left)
                val results = List(right) { i -> define(dest + i, checkNotNull(next)[dest + i - locals.size]) }
                emit(SsaOp.Call, call.opcode, args, immediate = callee.toLong(), outputs = results,
                    table = (call as? Instr.CallIndirect)?.tableIndex)
            }
            ScalarOp.RESUME -> emit(SsaOp.Resume)
            ScalarOp.RETURN -> emit(SsaOp.Return, inputs = listOf(read(left, root.signature.results.single())))
            ScalarOp.END -> emit(SsaOp.Return, inputs = root.signature.results.mapIndexed { i, type -> read(locals.size + i, type) })
            else -> {
                check(op.i32Arity() == 2)
                if (row.target == null) emit(SsaOp.Numeric, op, binary(), ValType.I32)
                else emit(SsaOp.Branch, op, binary())
            }
        }
    }
}

private fun Module.referenceEffect(ins: Instr): SsaEffect {
    val mutability = when (ins) {
        is Instr.StructGet -> (types[ins.typeIndex] as StructType).fields[ins.fieldIndex].mutability
        is Instr.ArrayGet -> (types[ins.typeIndex] as ArrayType).field.mutability
        Instr.ArrayLen, is Instr.RefCast -> return SsaEffect.Checked
        is Instr.RefNull, Instr.RefIsNull, is Instr.RefTest -> return SsaEffect.Pure
        else -> error("unsupported reference operation $ins")
    }
    return if (mutability == Mutability.VAR) SsaEffect.CheckedRead else SsaEffect.Checked
}

package io.heapy.kwasm.ir

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType

/** A guarded path with a single array access. Only the terminal instruction may mutate storage. */
internal class IndexedAccess(
    val receiver: Int, val storage: Int, val offset: Int, val signed: Boolean,
    val casts: List<RefType>, val conditions: List<Condition>, val calls: IntArray,
    val frames: Int, val locals: Int, val peak: Int, cost: Int, val lastCall: Int, val writes: Boolean,
) : InlinePlan(cost, results = if (writes) 0 else 1) {
    sealed interface Input
    object Index : Input
    object Length : Input
    class Field(val slot: Int) : Input
    class Literal(val value: Int) : Input
    class Condition(val opcode: Int, val left: Input, val right: Input?, val inverted: Boolean = false)
}

private const val MAX_DEPTH = 4
@InternalKwasmApi
public const val MAX_INDEXED_ACCESS_COST: Int = 64
private const val MAX_LOCALS = 16

/** Follow the fallthrough arm only. Any failed predicate, cast or read restarts at the callee entry. */
internal fun Module.indexedAccess(index: Int, body: List<Instr>, stores: Boolean = false): IndexedAccess? {
    if (index < importedFunctionCount || body.size !in 3..MAX_INDEXED_ACCESS_COST) return null
    if (body.none { it is Instr.ArrayGet || stores && it is Instr.ArraySet }) return null
    val type = functionType(index)
    val writes = stores && type.params.size == 3 && type.results.isEmpty()
    if (!writes && (type.params.size != 2 || type.results.size != 1)) return null
    val receiver = if (type.params[0] is RefType) 0 else 1
    if (type.params[receiver] !is RefType || type.params[1 - receiver] != ValType.I32) return null
    return AccessPath(this, writes).plan(index, receiver)
}

private class AccessPath(private val module: Module, private val writes: Boolean) {
    private object Receiver
    private object Element
    private object Payload
    private class Offset(val field: Int)

    private val casts = mutableListOf<RefType>()
    private val guards = mutableListOf<IndexedAccess.Condition>()
    private val calls = mutableListOf<Int>()
    private var storage: Int? = null
    private var offset = -1
    private var accessed = false
    private var signed = false
    private var cost = 0
    private var lastCall = 0
    private var frames = 0
    private var locals = 0
    private var peak = 0

    fun plan(index: Int, receiver: Int): IndexedAccess? {
        val stack = ArrayList<Any>(8)
        repeat(2) { stack += if (it == receiver) Receiver else IndexedAccess.Index }
        if (writes) stack += Payload
        if (!call(index, stack, 1, 0) || !accessed) return null
        if (!writes && stack.singleOrNull() !== Element) return null
        return IndexedAccess(receiver, storage ?: return null, offset, signed, casts, guards,
            calls.toIntArray(), frames, locals, peak, cost, lastCall, writes)
    }

    private fun call(index: Int, stack: ArrayList<Any>, depth: Int, live: Int): Boolean {
        if (depth > MAX_DEPTH) return false
        val local = index - module.importedFunctionCount
        val function = module.localFunctions.getOrNull(local) ?: return false
        val type = module.localFunctions.type(local)
        val count = type.params.size + function.locals.size
        if (count > MAX_LOCALS || type.results.size > 1 || function.body.size > MAX_INDEXED_ACCESS_COST - cost) return false
        val base = stack.size - type.params.size
        if (base < 0) return false
        val slots = arrayOfNulls<Any>(count)
        for (i in type.params.indices.reversed()) slots[i] = stack.removeAt(stack.lastIndex)
        frames = maxOf(frames, depth)
        locals = maxOf(locals, live + count)
        return path(function.body, slots, stack, depth, live + count, 0) && stack.size == base + type.results.size
    }

    private fun access(input: Any): Boolean {
        val slot = when (input) {
            Receiver -> -1
            is IndexedAccess.Field -> input.slot
            else -> return false
        }
        if (storage != null && storage != slot) return false
        storage = slot
        return true
    }

    private fun path(
        body: List<Instr>, slots: Array<Any?>, stack: ArrayList<Any>, depth: Int, live: Int, nesting: Int,
    ): Boolean {
        if (nesting > MAX_DEPTH) return false
        for ((pc, op) in body.withIndex()) {
            if (++cost > MAX_INDEXED_ACCESS_COST) return false
            if (writes && accessed && op !== Instr.Nop && op !== Instr.Return) return false
            when (op) {
                Instr.Nop -> Unit
                Instr.Return -> return nesting == 0 && pc == body.lastIndex
                is Instr.I32Const -> stack += IndexedAccess.Literal(op.value)
                is Instr.LocalGet -> stack += slots[op.index] ?: return false
                is Instr.LocalSet -> slots[op.index] = stack.removeAt(stack.lastIndex)
                is Instr.LocalTee -> slots[op.index] = stack.last()
                is Instr.RefCast -> {
                    if (op.descriptor || stack.lastOrNull() !== Receiver) return false
                    casts += op.targetType
                }
                is Instr.StructGet -> {
                    if (op.extension != Instr.PackedExtension.None || stack.removeAt(stack.lastIndex) !== Receiver) return false
                    stack += IndexedAccess.Field(op.fieldIndex)
                }
                Instr.ArrayLen -> {
                    if (!access(stack.removeAt(stack.lastIndex))) return false
                    stack += IndexedAccess.Length
                }
                is Instr.ArrayGet, is Instr.ArraySet -> {
                    if (accessed || writes != (op is Instr.ArraySet)) return false
                    // A suspended call, trap or second effect must never replay a committed write.
                    if (writes && (depth != 1 || nesting != 0 || stack.removeAt(stack.lastIndex) !== Payload)) return false
                    val at = stack.removeAt(stack.lastIndex)
                    offset = when (at) {
                        IndexedAccess.Index -> -1
                        is Offset -> at.field
                        else -> return false
                    }
                    if (!access(stack.removeAt(stack.lastIndex))) return false
                    accessed = true
                    if (op is Instr.ArrayGet) {
                        signed = op.extension == Instr.PackedExtension.Signed
                        stack += Element
                    }
                }
                is Instr.Call -> {
                    if (op.tail) return false
                    lastCall = cost
                    calls += op.funcIndex
                    if (!call(op.funcIndex, stack, depth + 1, live)) return false
                }
                Instr.RefIsNull -> {
                    val field = stack.removeAt(stack.lastIndex) as? IndexedAccess.Field ?: return false
                    stack += IndexedAccess.Condition(op.opcode, field, null)
                }
                is Instr.If -> {
                    if (op.blockType is BlockType.TypeIndex) return false
                    guards += stack.removeAt(stack.lastIndex) as? IndexedAccess.Condition ?: return false
                    if (!path(op.elseBody, slots, stack, depth, live, nesting + 1)) return false
                }
                else -> when (op.opcode) {
                    0x45 -> {
                        val input = stack.removeAt(stack.lastIndex) as? IndexedAccess.Condition ?: return false
                        stack += IndexedAccess.Condition(input.opcode, input.left, input.right, !input.inverted)
                    }
                    in 0x46..0x4f -> {
                        val right = stack.removeAt(stack.lastIndex) as? IndexedAccess.Input ?: return false
                        val left = stack.removeAt(stack.lastIndex) as? IndexedAccess.Input ?: return false
                        stack += IndexedAccess.Condition(op.opcode, left, right)
                    }
                    0x6a -> {
                        val right = stack.removeAt(stack.lastIndex)
                        val left = stack.removeAt(stack.lastIndex)
                        val other = if (left === IndexedAccess.Index) right else if (right === IndexedAccess.Index) left else return false
                        stack += Offset((other as? IndexedAccess.Field)?.slot ?: return false)
                    }
                    else -> return false
                }
            }
            peak = maxOf(peak, stack.size)
        }
        return true
    }
}

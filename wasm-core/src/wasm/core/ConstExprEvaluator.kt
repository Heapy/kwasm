package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType

/**
 * Evaluates a Wasm 3 constant (init) expression over a small value stack.
 *
 * In addition to numeric/reference constants, globals, and extended-const
 * integer arithmetic, this includes the GC constructors and reference
 * conversions classified as constant by the core specification.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class ConstExprEvaluator(private val instance: Instance) {

    public fun eval(expr: List<Instr>, expected: ValType): Value {
        val stack = ArrayDeque<Value>()
        val canonicalize = instance.store.config.canonicalizeNaNs
        for (ins in expr) {
            when (ins) {
                is I32Const -> stack.addLast(Value.I32(ins.value))
                is I64Const -> stack.addLast(Value.I64(ins.value))
                is F32Const -> stack.addLast(Value.F32(ins.value).canonicalizeNaN(canonicalize))
                is F64Const -> stack.addLast(Value.F64(ins.value).canonicalizeNaN(canonicalize))
                is RefNull -> stack.addLast(nullRefFor(ins.heap))
                is RefFunc -> stack.addLast(Value.Ref.Func(ins.funcIndex, instance))
                is FcIndex -> when (ins.opcode) {
                    0x23 -> stack.addLast(instance.globals[ins.index].value.canonicalizeNaN(canonicalize))
                    else -> throw IllegalArgumentException("const expr opcode ${ins.opcode}")
                }
                is Simple -> when (ins.opcode) {
                    0x6A -> { val b = stack.removeLastI32(); val a = stack.removeLastI32(); stack.addLast(Value.I32(a + b)) }
                    0x6B -> { val b = stack.removeLastI32(); val a = stack.removeLastI32(); stack.addLast(Value.I32(a - b)) }
                    0x6C -> { val b = stack.removeLastI32(); val a = stack.removeLastI32(); stack.addLast(Value.I32(a * b)) }
                    0x7C -> { val b = stack.removeLastI64(); val a = stack.removeLastI64(); stack.addLast(Value.I64(a + b)) }
                    0x7D -> { val b = stack.removeLastI64(); val a = stack.removeLastI64(); stack.addLast(Value.I64(a - b)) }
                    0x7E -> { val b = stack.removeLastI64(); val a = stack.removeLastI64(); stack.addLast(Value.I64(a * b)) }
                    else -> throw IllegalArgumentException("const expr simple opcode ${ins.opcode}")
                }
                is Gc -> evalGc(ins, stack)
                else -> throw IllegalArgumentException("const expr instr $ins")
            }
        }
        if (stack.size != 1) throw IllegalArgumentException("const expr produced ${stack.size} values")
        return stack.last()
    }

    public fun evalRef(expr: List<Instr>, @Suppress("UNUSED_PARAMETER") type: RefType): Value.Ref =
        eval(expr, ValType.I32) as Value.Ref

    private fun nullRefFor(heap: HeapType): Value.Ref = when (heap) {
        HeapType.Extern, HeapType.NoExtern -> Value.NULL_EXTERN
        HeapType.Exn, HeapType.NoExn -> Value.NULL_EXN
        HeapType.Func, HeapType.NoFunc -> Value.NULL_FUNC
        is HeapType.Index ->
            if (instance.module.types.getOrNull(heap.value) is FuncType) {
                Value.NULL_FUNC
            } else {
                Value.NULL_GC
            }
        else -> Value.NULL_GC
    }

    private fun evalGc(instruction: Gc, stack: ArrayDeque<Value>) {
        when (instruction.subOpcode) {
            0, 1 -> {
                val defaults = instruction.subOpcode == 1
                val struct = instance.newStruct(instruction.firstIndex, defaults, stack)
                if (!defaults) {
                    for (i in struct.fields.indices.reversed()) struct.fields[i] = stack.removeLast()
                }
                stack.addLast(Value.Ref.Gc(struct))
            }
            6, 7, 8 -> {
                val length = if (instruction.subOpcode == 8) instruction.count else stack.removeLastI32()
                val array = instance.newArray(instruction.firstIndex, length, defaults = instruction.subOpcode == 7, constants = stack)
                when (instruction.subOpcode) {
                    6 -> array.elements.fill(stack.removeLast())
                    8 -> for (i in array.elements.indices.reversed()) array.elements[i] = stack.removeLast()
                }
                stack.addLast(Value.Ref.Gc(array))
            }
            26 -> stack.addLast((stack.removeLast() as Value.Ref).internalizeExtern())
            27 -> stack.addLast((stack.removeLast() as Value.Ref).externalizeAny())
            28 -> {
                val value = stack.removeLastI32()
                stack.addLast(Value.Ref.I31(value shl 1 shr 1))
            }
            else -> throw IllegalArgumentException(
                "non-constant GC instruction 0xfb/${instruction.subOpcode}",
            )
        }
    }

    private fun ArrayDeque<Value>.removeLastI32(): Int = (removeLast() as Value.I32).v
    private fun ArrayDeque<Value>.removeLastI64(): Long = (removeLast() as Value.I64).v
}

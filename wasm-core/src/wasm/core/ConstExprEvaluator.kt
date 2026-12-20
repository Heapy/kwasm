package io.heapy.kwasm

import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.ir.lower

/** One scratch stack per initialization, kept separate from any parked invocation. */
internal class ConstExprEvaluator(
    val instance: Instance,
    val parent: ConstExprEvaluator? = null,
) {
    private val canonicalize = instance.store.config.canonicalizeNaNs
    private val limits = instance.store.config.limits
    private var scratch: RuntimeValueStack? = null

    fun visitReferences(trace: HeapTrace) {
        scratch?.visitReferences(trace)
    }

    fun evalRef(expr: List<Instr>): Value.Ref = eval(expr) as Value.Ref

    fun evalIndex(expr: List<Instr>, type: IndexType): ULong = when (type) {
        IndexType.I32 -> (eval(expr) as Value.I32).v.toUInt().toULong()
        IndexType.I64 -> (eval(expr) as Value.I64).v.toULong()
    }

    fun eval(expr: List<Instr>): Value {
        // Most offsets, element entries and globals need only their final boxed value.
        when (val ins = expr.singleOrNull()) {
            is I32Const -> return Value.I32(ins.value)
            is I64Const -> return Value.I64(ins.value)
            is F32Const -> return Value.F32(ins.value).canonicalizeNaN(canonicalize)
            is F64Const -> return Value.F64(ins.value).canonicalizeNaN(canonicalize)
            is RefNull, is RefFunc, is GlobalGet, is Simd.Constant -> return binding(ins).canonicalizeNaN(canonicalize)
            else -> Unit
        }
        val stack = scratch ?: RuntimeValueStack(initialCapacity = 8).also { scratch = it }
        for (pc in expr.indices) {
            when (val ins = expr[pc]) {
                is I32Const -> stack.addLastI32(ins.value)
                is I64Const -> stack.addLastI64(ins.value)
                is F32Const -> stack.addLastF32(ins.value)
                is F64Const -> stack.addLastF64(ins.value)
                is Simd.Constant -> stack.addLastV128(ins.low, ins.high)
                is Numeric -> execNumeric(ins.opcode, stack)
                is Gc -> execGc(instance, stack, lower(ins), expr, pc)
                else -> stack.addLast(binding(ins))
            }
            if (canonicalize) stack.canonicalizeTopNaN()
            limits.ensureValueLimit(stack.size)
        }
        check(stack.size == 1) { "expected one result from validated constant expression" }
        return stack.removeLast()
    }

    private fun binding(ins: Instr): Value = when (ins) {
        is Simd.Constant -> vector(ins.low, ins.high)
        is RefNull -> nullValue(ins.heap, instance.module)
        is RefFunc -> Value.Ref.Func(ins.funcIndex, instance)
        is GlobalGet -> instance.globals[ins.index].value
        else -> error("invalid constant instruction $ins")
    }
}

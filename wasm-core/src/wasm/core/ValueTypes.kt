package io.heapy.kwasm

import io.heapy.kwasm.binary.AnyRefType
import io.heapy.kwasm.binary.ContType
import io.heapy.kwasm.binary.ExternRefType
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType

internal fun zeroOf(type: ValType, module: Module? = null): Value = when (type) {
    ValType.I32 -> Value.I32(0)
    ValType.I64 -> Value.I64(0L)
    ValType.F32 -> Value.F32(0f)
    ValType.F64 -> Value.F64(0.0)
    ValType.V128 -> Value.V128(ByteArray(16))
    is RefType -> nullValue(type.heap, module)
}

internal fun Value.valueType(): ValType = when (this) {
    is Value.I32 -> ValType.I32
    is Value.I64 -> ValType.I64
    is Value.F32 -> ValType.F32
    is Value.F64 -> ValType.F64
    is Value.V128 -> ValType.V128
    is Value.Ref.Func -> FuncRefType
    is Value.Ref.Extern -> ExternRefType
    is Value.Ref.Host -> ExternRefType
    is Value.Ref.I31 -> RefType(HeapType.I31, nullable = false)
    is Value.Ref.Gc -> value?.let { RefType(HeapType.Index(it.typeIndex), nullable = false) } ?: AnyRefType
    is Value.Ref.Cont -> RefType(value?.let { HeapType.Index(it.typeIndex) } ?: HeapType.NoCont, nullable = value == null)
    is Value.Ref.Exn -> RefType(HeapType.Exn, nullable = value == null)
    is Value.Ref.AnyExtern -> RefType(HeapType.Any, nullable = false)
}

internal fun Value.describeType(): String =
    if (this is Value.V128 && bytes.size != 16) "v128 with ${bytes.size} bytes" else valueType().toString()

internal fun Value.matches(type: ValType, module: Module? = null): Boolean = when (type) {
    ValType.I32 -> this is Value.I32
    ValType.I64 -> this is Value.I64
    ValType.F32 -> this is Value.F32
    ValType.F64 -> this is Value.F64
    ValType.V128 -> this is Value.V128 && bytes.size == 16
    is RefType -> this is Value.Ref && matchesReference(type, module)
}

internal fun nullValue(heap: HeapType, module: Module?): Value.Ref = when (heap) {
    HeapType.Extern, HeapType.NoExtern -> Value.NULL_EXTERN
    HeapType.Exn, HeapType.NoExn -> Value.NULL_EXN
    HeapType.Cont, HeapType.NoCont -> Value.NULL_CONT
    HeapType.Func, HeapType.NoFunc -> Value.NULL_FUNC
    is HeapType.Index ->
        when (module?.types?.getOrNull(heap.value)) {
            is FuncType -> Value.NULL_FUNC
            is ContType -> Value.NULL_CONT
            else -> Value.NULL_GC
        }
    else -> Value.NULL_GC
}

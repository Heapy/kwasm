package io.heapy.kwasm.ir

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.SimdOperator

/** Both 16-byte reads precede the write, including for overlapping unaligned addresses. */
@InternalKwasmApi
@ConsistentCopyVisibility
public data class VectorKernelSpec internal constructor(
    public val operation: SimdOperator,
    public val left: Int,
    public val right: Int,
    public val output: Int,
) {
    internal val displacement: Int get() = maxOf(left, right, output)
}

/** A trusted, non-suspending leaf. Never retain the current memory or its address. */
@InternalKwasmApi
public fun interface VectorKernel {
    public fun run(memory: ByteArray, base: Int)
}

/** Returning null preserves the ordinary register schedule for this expression. */
@InternalKwasmApi
public fun interface VectorCompiler {
    public fun compile(spec: VectorKernelSpec): VectorKernel?
}

internal class VectorBinding(val spec: VectorKernelSpec, val kernel: VectorKernel)

/**
 * The only intervening instruction is an elided local.get of the very same address.
 * All vector results die in the group. Guarding all three ranges at the first load
 * permits precise replay on failure without undoing any guest-visible state.
 */
internal fun ScalarGraph.scheduleVectorKernels(compiler: VectorCompiler): Array<VectorBinding>? {
    var bindings: MutableList<VectorBinding>? = null
    for (i in 0 until rows.size - 4) {
        val x = rows[i]
        if (x.omitted || x.opcode != ScalarOp.SIMD_MEMORY || x.simd.operation.subOpcode != 0 ||
            x.left !in 0 until locals || x.destination < locals || x.height < 2
        ) continue
        val get = rows[i + 1]
        val y = rows[i + 2]
        val op = rows[i + 3]
        val store = rows[i + 4]
        if (get.opcode != ScalarOp.MOVE || !get.omitted || get.left != x.left ||
            (get.scope.body.getOrNull(get.pc) as? Instr.LocalGet)?.index != x.left ||
            y.opcode != ScalarOp.SIMD_MEMORY || y.simd.operation.subOpcode != 0 ||
            op.opcode != ScalarOp.SIMD || store.opcode != ScalarOp.SIMD_MEMORY ||
            store.simd.operation.subOpcode != 11 || y.omitted || op.omitted || store.omitted
        ) continue
        when (op.simd.operation.subOpcode) {
            0xae, 0xb1, 0xb5 -> Unit // i32x4.add, sub, mul
            else -> continue
        }
        if ((0..4).any { d ->
                val row = rows[i + d]
                row.scope !== x.scope || row.pc != x.pc + d || row.offset != x.offset + d ||
                    row.cost != 1 || row.target != null || d != 0 && row.entry != null
            }
        ) continue
        if (y.destination < locals || op.destination < locals ||
            y.left != x.left || store.left != x.left || y.leftName != x.leftName || store.leftName != x.leftName ||
            op.left != x.destination || op.right != y.destination || op.lastReads != 3 ||
            op.leftName != i + 1 || op.rightName != i + 3 || store.rightName != i + 4 ||
            store.right != op.destination || store.lastReads and 2 == 0
        ) continue
        val spec = VectorKernelSpec(
            op.simd.operation, (x.simd as Instr.Simd.Memory).offset.toInt(),
            (y.simd as Instr.Simd.Memory).offset.toInt(), (store.simd as Instr.Simd.Memory).offset.toInt(),
        )
        val kernel = compiler.compile(spec) ?: continue
        val table = bindings ?: mutableListOf<VectorBinding>().also { bindings = it }
        rows[i] = ScalarRow(
            x.scope, x.pc, x.height, RegisterOp.VECTOR_KERNEL, table.size, x.left, spec.displacement, null, 5,
        ).also {
            it.offset = x.offset
            it.entry = x.entry
            it.recovery = x.recovery
        }
        table += VectorBinding(spec, kernel)
        y.omitted = true
        op.omitted = true
        store.omitted = true
    }
    return bindings?.toTypedArray()
}

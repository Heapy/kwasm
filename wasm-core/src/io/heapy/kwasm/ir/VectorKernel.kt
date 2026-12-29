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
    override val output: Int,
) : VectorLoopSpec() {
    internal override val traffic: Int get() = 48
    internal override val displacement: Int get() = maxOf(left, right, output)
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

internal sealed class VectorBinding(val spec: VectorLoopSpec) {
    class Operation(spec: VectorKernelSpec, val kernel: VectorKernel) : VectorBinding(spec)
    class Loop(spec: VectorLoopSpec, val region: VectorLoop, val kernel: VectorLoopKernel) : VectorBinding(spec)
}

/** i32x4.add, i32x4.sub and i32x4.mul share the same four-lane schedule. */
@Suppress("NOTHING_TO_INLINE")
internal inline fun isI32x4Arithmetic(op: Int): Boolean = op == 0xae || op == 0xb1 || op == 0xb5

private fun ScalarGraph.memoryPattern(i: Int): VectorLoopSpec? {
    val x = rows[i]
    val access = x.simd as Instr.Simd.Memory
    if (access.operation.subOpcode == 11) {
        val value = x.scope.body[1] as? Instr.Simd.Constant ?: return null
        if (x.rightName != i || x.right != rows[i - 1].destination) return null
        return VectorFill(value.low, value.high, access.offset.toInt())
    }
    if (access.operation.subOpcode != 0) return null
    val store = rows[i + 1]
    if (store.opcode != ScalarOp.SIMD_MEMORY || store.simd.operation.subOpcode != 11 ||
        store.omitted || store.left != x.left || store.leftName != x.leftName ||
        store.rightName != i + 1 || store.right != x.destination || store.lastReads and 2 == 0
    ) return null
    return VectorCopy(access.offset.toInt(), (store.simd as Instr.Simd.Memory).offset.toInt())
}

/**
 * Only single-entry groups with no live vector results qualify. Keep the first
 * memory effect's recovery map so a failed range proof can replay from that PC.
 */
internal fun ScalarGraph.scheduleVectorKernels(
    compiler: VectorCompiler?, loops: VectorLoopCompiler?,
): Array<VectorBinding>? {
    var bindings: MutableList<VectorBinding>? = null
    fun bind(i: Int, count: Int, binding: VectorBinding) {
        val x = rows[i]
        val table = bindings ?: mutableListOf<VectorBinding>().also { bindings = it }
        rows[i] = ScalarRow(
            x.scope, x.pc, x.height, RegisterOp.VECTOR_KERNEL, table.size, x.left, binding.spec.displacement, null, count,
        ).also {
            it.offset = x.offset
            it.entry = x.entry
            it.recovery = x.recovery
        }
        table += binding
        for (j in 1 until count) rows[i + j].omitted = true
    }
    for (i in 0 until rows.size - 4) {
        val x = rows[i]
        if (x.omitted || x.opcode != ScalarOp.SIMD_MEMORY || x.left !in 0 until locals ||
            x.destination < locals || x.height < 2
        ) continue
        if (loops != null && i >= 2 && x.pc == 2 && x.scope.body.size in 10..11) {
            val spec = memoryPattern(i)
            if (spec != null) {
                val count = if (spec is VectorCopy) 2 else 1
                val loop = vectorLoop(i, count) ?: continue
                val kernel = loops.compile(spec) ?: continue
                bind(i, count, VectorBinding.Loop(spec, loop, kernel))
                continue
            }
        }
        if (x.simd.operation.subOpcode != 0) continue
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
        if (!isI32x4Arithmetic(op.simd.operation.subOpcode)) continue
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
        val loop = if (loops == null) null else vectorLoop(i, 5)
        val kernel = if (loop != null) loops?.compile(spec) else null
        val binding = if (kernel != null) VectorBinding.Loop(spec, checkNotNull(loop), kernel)
        else VectorBinding.Operation(spec, compiler?.compile(spec) ?: continue)
        bind(i, 5, binding)
    }
    return bindings?.toTypedArray()
}

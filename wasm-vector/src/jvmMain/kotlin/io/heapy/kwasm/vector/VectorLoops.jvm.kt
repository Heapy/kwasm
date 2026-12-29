package io.heapy.kwasm.vector

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.ir.VectorCopy
import io.heapy.kwasm.ir.VectorFill
import io.heapy.kwasm.ir.VectorInterrupt
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorLoopSpec

@InternalKwasmApi
public actual fun vectorTargets(): List<VectorTarget> = listOf(VectorTarget.VectorApi)

@InternalKwasmApi
public actual fun newVectorInterrupt(): VectorInterrupt? = null

internal actual fun compileLoop(
    target: VectorTarget, spec: VectorLoopSpec, trace: VectorCallTrace?,
): VectorLoopKernel = when (spec) {
    is VectorKernelSpec -> VectorOps(spec)
    is VectorCopy -> VectorOps.copy(spec.source, spec.output)
    is VectorFill -> VectorOps.fill(spec.low, spec.high, spec.output)
}

package io.heapy.kwasm.vector

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.TierEstimator
import io.heapy.kwasm.ir.VectorInterrupt
import io.heapy.kwasm.ir.VectorLoopCompiler
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorLoopSpec

@InternalKwasmApi
public enum class VectorTarget { VectorApi, Neon, SSE2, SSE41, AVX2 }

/** Targets available to this process, in increasing order of preference. */
@InternalKwasmApi
public expect fun vectorTargets(): List<VectorTarget>

/** Diagnostic callback for Native calls, after releasing all pins. */
@InternalKwasmApi
public fun interface VectorCallTrace {
    public fun record(guestPins: Int, flagPins: Int, foreignCalls: Int)
}

/** A compiler may be shared by stores. Each store needs its own interrupt. */
@InternalKwasmApi
public fun platformVectorLoops(
    target: VectorTarget = vectorTargets().last(),
    trace: VectorCallTrace? = null,
): VectorLoopCompiler {
    require(target in vectorTargets()) { "Unsupported vector target $target" }
    return VectorLoopCompiler { compileLoop(target, it, trace) }
}

internal expect fun compileLoop(target: VectorTarget, spec: VectorLoopSpec, trace: VectorCallTrace?): VectorLoopKernel

@InternalKwasmApi
public expect fun newVectorInterrupt(): VectorInterrupt?

/** Install before invoking guest code. The optional estimator uses the same policy as [Store.installVectorLoops]. */
@InternalKwasmApi
public fun Store.installPlatformVectorLoops(
    target: VectorTarget = vectorTargets().last(),
    estimate: TierEstimator? = null,
    cacheLimitBytes: Int = 0,
): Unit = installVectorLoops(platformVectorLoops(target), estimate, cacheLimitBytes, newVectorInterrupt())

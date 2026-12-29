@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.vector

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.ir.VectorCopy
import io.heapy.kwasm.ir.VectorFill
import io.heapy.kwasm.ir.VectorInterrupt
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorLoopSpec
import io.heapy.kwasm.ir.VectorSignalPoll
import io.heapy.kwasm.kotlinVectorLoops
import io.heapy.kwasm.vector.intrinsics.kwasm_aot
import io.heapy.kwasm.vector.intrinsics.kwasm_interrupt
import io.heapy.kwasm.vector.intrinsics.kwasm_loop
import io.heapy.kwasm.vector.intrinsics.kwasm_max_isa
import io.heapy.kwasm.vector.intrinsics.kwasm_transfer
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

@InternalKwasmApi
public actual fun vectorTargets(): List<VectorTarget> = buildList {
    val highest = kwasm_max_isa()
    if (highest == 1) add(VectorTarget.Neon) else {
        add(VectorTarget.SSE2)
        if (highest >= 3) add(VectorTarget.SSE41)
        if (highest >= 4) add(VectorTarget.AVX2)
    }
}

private class Interrupt : VectorInterrupt {
    val flag = ByteArray(1)
    override fun request() = flag.usePinned { kwasm_interrupt(it.addressOf(0), 1) }
}

@InternalKwasmApi
public actual fun newVectorInterrupt(): VectorInterrupt? = Interrupt()

private fun VectorLoopSpec.runNative(
    isa: Int, base: CPointer<ByteVar>, length: Int, flag: CPointer<ByteVar>?,
): Int = when (this) {
    is VectorKernelSpec -> kwasm_loop(isa, operation.subOpcode, base, length, left, right, output, flag)
    is VectorCopy -> kwasm_transfer(base, length, source, output, 0, 0, flag)
    is VectorFill -> kwasm_transfer(base, length, -1, output, low, high, flag)
}

internal actual fun compileLoop(
    target: VectorTarget, spec: VectorLoopSpec, trace: VectorCallTrace?,
): VectorLoopKernel {
    val isa = when (target) {
        VectorTarget.Neon -> 1
        VectorTarget.SSE2 -> 2
        VectorTarget.SSE41 -> 3
        VectorTarget.AVX2 -> 4
        VectorTarget.VectorApi -> error("JVM only")
    }
    // Fuel is settled by the same Kotlin poll as in the VM. Only a signal-only
    // poll can delegate all backedges to the native loop.
    val stepped = if (spec is VectorKernelSpec) perVector(isa, spec, trace)
    else checkNotNull(kotlinVectorLoops.compile(spec))
    return VectorLoopKernel { bytes, start, end, poll ->
        val signal = (poll as? VectorSignalPoll)?.interrupt as? Interrupt
        if (poll != null && signal == null) return@VectorLoopKernel stepped.run(bytes, start, end, poll)
        val completed = bytes.usePinned { memory ->
            val base = memory.addressOf(start)
            if (signal == null) spec.runNative(isa, base, end - start, null)
            else signal.flag.usePinned { token ->
                val flag = token.addressOf(0)
                // Reset before sampling pending so a concurrent request cannot be erased.
                kwasm_interrupt(flag, 0)
                val length = if (poll.pending) 16 else end - start
                spec.runNative(isa, base, length, flag)
            }
        }
        trace?.record(1, if (signal == null) 0 else 1, 1)
        start + completed
    }
}

private fun perVector(isa: Int, spec: VectorKernelSpec, trace: VectorCallTrace?) =
    VectorLoopKernel { bytes, start, end, poll ->
        val op = spec.operation.subOpcode
        var p = start
        bytes.usePinned { memory ->
            do {
                kwasm_aot(isa, op, memory.addressOf(p), spec.left, spec.right, spec.output)
                p += 16
            } while (p < end && poll?.advance() != false)
        }
        trace?.record(1, 0, (p - start) / 16)
        p
    }

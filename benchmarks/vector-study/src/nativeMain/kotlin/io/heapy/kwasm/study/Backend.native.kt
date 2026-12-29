@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.native.runtime.NativeRuntimeApi::class,
    ExperimentalStdlibApi::class)

package io.heapy.kwasm.study

import io.heapy.kwasm.ir.VectorInterrupt
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorLoopSpec
import io.heapy.kwasm.ir.VectorPoll
import io.heapy.kwasm.kotlinVectorLoops
import io.heapy.kwasm.study.intrinsics.kwasm_code_bytes
import io.heapy.kwasm.study.intrinsics.kwasm_compile
import io.heapy.kwasm.study.intrinsics.kwasm_has_jit
import io.heapy.kwasm.study.intrinsics.kwasm_release
import io.heapy.kwasm.study.intrinsics.kwasm_run
import io.heapy.kwasm.vector.VectorCallTrace
import io.heapy.kwasm.vector.intrinsics.kwasm_aot
import io.heapy.kwasm.vector.newVectorInterrupt
import io.heapy.kwasm.vector.platformVectorLoops
import io.heapy.kwasm.vector.vectorTargets
import kotlin.native.runtime.GC
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

internal actual fun platformBackends(): List<String> = buildList {
    for (target in vectorTargets()) add(target.name.lowercase())
    if (kwasm_has_jit() != 0) add("generated")
}

internal actual fun platformBackend(name: String): Backend {
    require(name in platformBackends())
    if (name == "generated") return ClangBackend()
    val isa = isa(name)
    return object : Backend(name) {
        override fun emit(spec: VectorKernelSpec): VectorKernel = VectorKernel { bytes, p ->
            bytes.usePinned {
                pins?.recordOperation()
                kwasm_aot(isa, spec.operation.subOpcode, it.addressOf(p), spec.left, spec.right, spec.output)
            }
        }
    }
}

private fun Pins.recordOperation() {
    guest++
    foreignCalls++
}

private fun isa(name: String): Int = when (name) {
    "neon" -> 1
    "sse2" -> 2
    "sse41" -> 3
    "avx2" -> 4
    else -> error("unsupported ISA")
}

/** Estimate managed heap traffic between adjacent collections. Compare to an empty control. */
internal actual fun allocatedBytes(body: () -> Unit): Long {
    GC.collect()
    val before = checkNotNull(GC.lastGCInfo)
    body()
    GC.collect()
    val after = checkNotNull(GC.lastGCInfo)
    check(after.epoch == before.epoch + 1) { "collection during allocation probe" }
    return after.memoryUsageBefore.getValue("heap").totalObjectsSizeBytes -
        before.memoryUsageAfter.getValue("heap").totalObjectsSizeBytes
}

private class ClangBackend : Backend("generated") {
    private val handles = mutableListOf<COpaquePointer>()

    override fun emit(spec: VectorKernelSpec): VectorKernel? {
        val code = kwasm_compile(spec.operation.subOpcode, spec.left, spec.right, spec.output) ?: return null
        handles += code
        bytes += kwasm_code_bytes(code)
        return VectorKernel { bytes, p ->
            bytes.usePinned {
                pins?.recordOperation()
                kwasm_run(code, it.addressOf(p))
            }
        }
    }

    override fun close() {
        super.close()
        for (code in handles) kwasm_release(code)
        handles.clear()
    }
}

internal actual fun platformLoops(): List<String> =
    vectorTargets().flatMap { target ->
        val isa = target.name.lowercase()
        listOf("repin-$isa", "pinned-$isa", "loop-$isa")
    }

internal actual fun platformLoop(name: String): LoopBackend {
    require(name in platformLoops())
    val target = vectorTargets().single { it.name.lowercase() == name.substringAfter('-') }
    val foreign = name.startsWith("loop-")
    val pinEach = name.startsWith("repin-")
    return object : LoopBackend(name) {
        override fun interrupt(): VectorInterrupt? = if (foreign) newVectorInterrupt() else null

        override fun emit(spec: VectorLoopSpec): VectorLoopKernel? {
            if (!foreign && spec !is VectorKernelSpec) return kotlinVectorLoops.compile(spec)
            if (pinEach) return repin(isa(target.name.lowercase()), spec as VectorKernelSpec)
            val trace = if (pins == null) null else VectorCallTrace { guest, flags, calls ->
                pins?.let {
                    it.guest += guest
                    it.flag += flags
                    it.foreignCalls += calls
                }
            }
            val loop = platformVectorLoops(target, trace).compile(spec) ?: return null
            if (foreign) return loop
            // Without a latch, the library polls in Kotlin inside a single pin.
            val noSignals = VectorPoll { true }
            return VectorLoopKernel { bytes, start, end, poll ->
                loop.run(bytes, start, end, poll ?: noSignals)
            }
        }

        private fun repin(isa: Int, spec: VectorKernelSpec) = VectorLoopKernel { bytes, start, end, poll ->
            val op = spec.operation.subOpcode
            val stats = pins
            var p = start
            do {
                bytes.usePinned { memory ->
                    stats?.recordOperation()
                    kwasm_aot(isa, op, memory.addressOf(p), spec.left, spec.right, spec.output)
                }
                p += 16
            } while (p < end && poll?.advance() != false)
            p
        }
    }
}

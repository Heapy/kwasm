@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.native.runtime.NativeRuntimeApi::class,
    ExperimentalStdlibApi::class)

package io.heapy.kwasm.study

import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.study.intrinsics.kwasm_aot
import io.heapy.kwasm.study.intrinsics.kwasm_code_bytes
import io.heapy.kwasm.study.intrinsics.kwasm_compile
import io.heapy.kwasm.study.intrinsics.kwasm_has_jit
import io.heapy.kwasm.study.intrinsics.kwasm_max_isa
import io.heapy.kwasm.study.intrinsics.kwasm_release
import io.heapy.kwasm.study.intrinsics.kwasm_run
import kotlin.native.runtime.GC
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

internal actual fun platformBackends(): List<String> = buildList {
    val highest = kwasm_max_isa()
    if (highest == 1) add("neon") else {
        add("sse2")
        if (highest >= 3) add("sse41")
        if (highest >= 4) add("avx2")
    }
    if (kwasm_has_jit() != 0) add("generated")
}

internal actual fun platformBackend(name: String): Backend {
    require(name in platformBackends())
    if (name == "generated") return ClangBackend()
    val isa = when (name) {
        "neon" -> 1
        "sse2" -> 2
        "sse41" -> 3
        "avx2" -> 4
        else -> error("unsupported ISA")
    }
    return object : Backend(name) {
        override fun emit(spec: VectorKernelSpec): VectorKernel = VectorKernel { bytes, p ->
            bytes.usePinned {
                kwasm_aot(isa, spec.operation.subOpcode, it.addressOf(p), spec.left, spec.right, spec.output)
            }
        }
    }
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
        return VectorKernel { bytes, p -> bytes.usePinned { kwasm_run(code, it.addressOf(p)) } }
    }

    override fun close() {
        super.close()
        for (code in handles) kwasm_release(code)
        handles.clear()
    }
}

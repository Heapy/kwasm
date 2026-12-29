@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.study

import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import io.heapy.kwasm.study.foreign.kw_clang
import io.heapy.kwasm.study.foreign.kw_code_bytes
import io.heapy.kwasm.study.foreign.kw_patch
import io.heapy.kwasm.study.foreign.kw_release
import kotlin.time.Duration.Companion.seconds

private val cache = SharedCodeCache(1024 * 1024, timeout = 5.seconds)

internal fun finishNativeJit(report: Boolean) {
    if (report) println("CACHE regions=${cache.size} bytes=${cache.bytes}")
    cache.clear()
}

internal fun installNativeJit(policy: String, module: Module, store: Store, target: String): Boolean {
    val backend = if (policy == "patch") NativeBackend.Patch else NativeBackend.Clang
    val generator = NativeGenerator(backend, target, store.config.canonicalizeNaNs)
    var armed = false
    module.visitLoops { function, path ->
        if (path == null) return@visitLoops
        if (store.installJitLoop(module, function, path, HOT_AFTER, cache, generator) { region, _ ->
            val patch = region.patch
            val code = if (patch != null) kw_patch(patch.stencil, patch.multiplier) else kw_clang(region.source)
            if (code == null) return@installJitLoop null
            GeneratedCode(region.bind(ForeignKernel(code)), kw_code_bytes(code)) { kw_release(code) }
        }) armed = true
    }
    return armed
}

package io.heapy.kwasm.study

import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.SharedCodeCache
import io.heapy.kwasm.compiler.installJvmLoop
import io.heapy.kwasm.compiler.visitLoops
import kotlin.time.Duration.Companion.seconds

// One application-level cache. Restored stores still have to reach the label and pass their own poll.
private val cache = SharedCodeCache(1024 * 1024, timeout = 5.seconds)

internal fun finishJit(report: Boolean) {
    if (report) println("CACHE regions=${cache.size} bytes=${cache.bytes}")
    cache.clear()
}

internal fun installJit(module: Module, store: Store, closed: Boolean = false): Boolean {
    var armed = false
    module.visitLoops { function, path ->
        if (path != null && store.installJvmLoop(module, function, path, HOT_AFTER, cache, closed)) armed = true
    }
    return armed
}

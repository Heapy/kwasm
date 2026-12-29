package io.heapy.kwasm.compiler

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module

/** Request a hidden JVM class after the specified number of successful backedges. */
@InternalKwasmApi
public fun Store.installJvmLoop(
    module: Module,
    function: Int,
    path: List<Int>,
    backedges: Int,
    cache: SharedCodeCache,
    closedLoopsOnly: Boolean = false,
): Boolean = installJitLoop(
    module, function, path, backedges, cache, JvmGenerator(config.canonicalizeNaNs, closedLoopsOnly),
) { code, _ ->
    try {
        GeneratedCode(code.defineHidden(), code.bytes.size)
    } catch (_: IllegalAccessException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

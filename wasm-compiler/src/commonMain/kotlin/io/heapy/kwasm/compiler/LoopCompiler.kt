package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module

/**
 * Arm a single loop, selected by its Wasm instruction path. No code or caller state is
 * retained on a failed request. The cache and the loader own only store-independent code.
 */
@InternalKwasmApi
public fun <T> Store.installJitLoop(
    module: Module,
    function: Int,
    path: List<Int>,
    backedges: Int,
    cache: SharedCodeCache,
    generator: CodeGenerator<T>,
    load: (T, CompilationBudget) -> GeneratedCode?,
): Boolean {
    val location = path.toList()
    val compiler = KwasmCompiler(module, generator)
    return installHotLoop(module, function, location, backedges, generator.spec) { body ->
        val key = CodeKey(compiler.id, function, body)
        val region = cache.getOrCompile(key) { budget ->
            val compiled = compiler.compileRegion(function, location) as? Compilation.Emitted
                ?: return@getOrCompile null
            if (compiled.bytes > budget.maxBytes || budget.expired) return@getOrCompile null
            load(compiled.output, budget)
        }
        region?.let { CompiledModule(compiler.id, listOf(it)) }
    }
}

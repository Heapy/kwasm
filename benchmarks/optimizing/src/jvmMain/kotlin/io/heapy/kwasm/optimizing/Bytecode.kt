package io.heapy.kwasm.optimizing

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*

internal actual fun bytecode(module: Module, sites: List<CompilationSite>): CompiledModule {
    val result = KwasmCompiler(module, JvmGenerator()).compileModule(sites = sites)
    check(result.refusals.isEmpty())
    return CompiledModule(result.id, result.emitted.map { it.defineHidden() })
}

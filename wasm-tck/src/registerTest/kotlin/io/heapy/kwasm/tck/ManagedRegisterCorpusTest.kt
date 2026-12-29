package io.heapy.kwasm.tck

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.compiler.KwasmCompiler
import io.heapy.kwasm.compiler.ManagedRegisterGenerator
import kotlin.test.Test
import kotlinx.coroutines.runBlocking

class ManagedRegisterCorpusTest {
    @Test
    fun referencesExecuteTheSameCommands(): Unit = runBlocking {
        val coverage = CompiledCoverage("Managed register")
        check(runCompiledCorpus("Managed register") { module, store ->
            val generator = ManagedRegisterGenerator(ManagedCalls.Inline, store.config.canonicalizeNaNs)
            val compilation = KwasmCompiler(module, generator).compileModule()
            if (compilation.emitted.isNotEmpty()) {
                coverage.install(module, store, CompiledModule(compilation.id, compilation.emitted))
            }
        })
        coverage.report(requireEntries = true)
    }
}

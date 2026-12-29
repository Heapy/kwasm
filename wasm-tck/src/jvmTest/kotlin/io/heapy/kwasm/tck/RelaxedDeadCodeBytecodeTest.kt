package io.heapy.kwasm.tck

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.compiler.CompilationSite
import io.heapy.kwasm.compiler.JvmGenerator
import io.heapy.kwasm.compiler.KwasmCompiler
import io.heapy.kwasm.compiler.visitLoops
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RelaxedDeadCodeBytecodeTest {
    @Test
    fun generatedLoopCanResumeInTheInterpreter(): Unit = runBlocking {
        checkRelaxedLoop { module, store ->
            val compiler = KwasmCompiler(module, JvmGenerator(store.config.canonicalizeNaNs))
            val loops = buildList {
                module.visitLoops { fn, path -> if (path != null) add(CompilationSite(fn, path)) }
            }
            val result = compiler.compileModule(sites = listOf(loops.single()))
            assertTrue(result.emitted.size == 1, result.refusals.toString())
            val regions = result.emitted.map { it.defineHidden() }
            assertTrue(store.installCompiledModule(module, CompiledModule(compiler.id, regions), compiler.id.spec))
        }
    }
}

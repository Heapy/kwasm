package io.heapy.kwasm.tck

import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.compiler.JvmGenerator
import io.heapy.kwasm.compiler.KwasmCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ThreadBytecodeTest {
    @Test
    fun generatedBackedgesObeyTheSameQuantumAsTheStepInterpreter(): Unit = runBlocking {
        val stepped = checkThreadTurns(step = true)
        val actual = checkThreadTurns { module, store ->
            val compiler = KwasmCompiler(module, JvmGenerator(store.config.canonicalizeNaNs))
            val regions = compiler.compileModule().emitted.map { it.defineHidden() }
            assertTrue(store.installCompiledModule(module, CompiledModule(compiler.id, regions), compiler.id.spec))
        }
        assertEquals(stepped, actual)
    }
}

package io.heapy.kwasm.tck

import io.heapy.kwasm.tck.aot.compiledArtifact
import kotlin.test.Test
import kotlinx.coroutines.runBlocking

class KotlinAotCorpusTest {
    @Test
    fun kotlinAotExecutesTheSameCommands(): Unit = runBlocking {
        val coverage = CompiledCoverage("Kotlin AOT")
        val proposal = selectedProposal()
        check(runCompiledCorpus("Kotlin AOT") { module, store ->
            compiledArtifact(module.encodedSha256().toHexString(), proposal)?.let { coverage.install(module, store, it) }
        })
        coverage.report(requireEntries = true)
    }
}

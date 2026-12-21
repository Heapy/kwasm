package io.heapy.kwasm.tck

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

class ConfiguredWasiTestsuiteJvmTest {
    @Test
    fun configuredPreview2() = components(2)

    @Test
    fun configuredPreview3() = components(3)

    private fun components(minor: Int) = runBlocking {
        val root = System.getProperty("kwasm.wasi.components.dir") ?: return@runBlocking
        verifyComponents(minor, { java.nio.file.Files.readAllBytes(java.nio.file.Path.of(root, it)) }, ::connectLoopback)
    }

    @Test
    fun configuredCompatibility() = runBlocking {
        val root = System.getProperty("kwasm.wasi.components.dir") ?: return@runBlocking
        verifyWasiCompatibility { name -> java.nio.file.Files.readAllBytes(java.nio.file.Path.of(root, name)) }
    }

    @Test
    fun configuredOfficialPreview1Corpus() = runBlocking {
        runConfiguredWasiTestsuite()
    }
}

private suspend fun runConfiguredWasiTestsuite() {
    val root = WasiTestsuitePlatform.configuredSuiteRoot() ?: return
    val cases = WasiTestsuitePlatform.loadPreview1Cases(root)
    assertTrue(
        cases.isNotEmpty(),
        "No wasm32-wasip1 .wasm fixtures found under configured wasi-testsuite root '$root'",
    )
    val exclusions = WasiTestsuiteExclusions.parse(
        WasiTestsuitePlatform.checkedInExclusions(),
    )
    exclusions.requireAllMatch(cases.map(WasiTestsuiteCase::id))
    val runner = WasiTestsuiteRunner(exclusions)
    val report = WasiTestsuiteReport(cases.map { runner.run(it) })
    println(report.description())
    report.requireSuccess()
}

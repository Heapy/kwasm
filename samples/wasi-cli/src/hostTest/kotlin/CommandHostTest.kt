@file:OptIn(io.heapy.kwasm.ExperimentalKwasmApi::class)

package io.heapy.kwasm.cli

import io.heapy.kwasm.wasi.BufferWasiOutput
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal fun verifyCommandHost(guest: String) {
    fun check(status: Int, vararg args: String): Pair<String, String> {
        val output = BufferWasiOutput()
        val errors = BufferWasiOutput()
        assertEquals(status, launch(arrayOf(*args), output, errors), errors.text())
        return output.text() to errors.text()
    }

    val (usage, stderr) = check(0, "--help")
    assertTrue(usage.startsWith("usage: kwasm "))
    assertEquals(ENTRY_OPTION.isNotEmpty(), "--entry=" in usage)
    assertEquals("", stderr)
    assertEquals("" to usage, check(2))
    val (empty, rejection) = check(1, "--entry=run", guest, "19")
    assertEquals("", empty)
    assertContains(rejection, "--entry")
    val (value, stats) = check(0, "--stats", guest, "10", "-3", "35")
    assertEquals("sum = 42\n", value)
    for (record in listOf("GcHeapStats", "GcTraceStats", "StorageStats", "CodeCacheStats")) {
        assertContains(stats, record)
    }
}

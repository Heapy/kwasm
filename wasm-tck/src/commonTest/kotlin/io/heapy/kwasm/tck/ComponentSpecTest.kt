package io.heapy.kwasm.tck

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class ComponentSpecTest {
    private val valid = """
        [{"name":"test.wasm","entry":"wasi:cli/run@0.3.3","imports":[],
        "expect":{"operations":[{"type":"run"},{"type":"read","id":"stdout","payload":"READY"},
        {"type":"write","id":"stdin","payload":"x"},{"type":"wait"}]}}]
    """.trimIndent()

    @Test
    fun preservesReadBeforeWriteAndRequiresAnExplicitEntry() {
        val actions = componentCases(valid, 3).single().operations
        assertEquals("READY", (actions.first() as Operation.Read).data)
        assertEquals("x", (actions.last() as Operation.Write).data)
        assertFails { componentCases(valid, 2) }
        assertFails { componentCases("[]", 3) }
        for ((key, replacement) in listOf(
            "test.wasm" to "../test.wasm",
            "run@0.3.3" to "run@0.2.0",
            "read" to "unrecognized",
            "write" to "wait",
            "wait" to "run",
            "stdin" to "stdout",
            "payload" to "unknown",
        )) assertFails("$key -> $replacement") { componentCases(valid.replace(key, replacement), 3) }
    }

    @Test
    fun rejectUnmatchedSocketsAndIncompleteServices() {
        val socket = valid.replace("read", "recv")
        assertFails { componentCases(socket, 3) }
        val http = valid.replace("wasi:cli/run", "wasi:http/handler")
            .replace("\"operations\"", "\"world\":\"wasi:http/service\",\"operations\"")
        assertFails { componentCases(http, 3) }
    }
}

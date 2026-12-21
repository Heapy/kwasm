package io.heapy.kwasm.tck

import io.heapy.kwasm.component.Component
import io.heapy.kwasm.component.ComponentLinkException
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.components.*
import kotlinx.coroutines.withTimeout
import kotlin.test.*

/** Reuse the same decoded inputs across host profiles, alternating the execution order. */
internal suspend fun verifyWasiCompatibility(read: (String) -> ByteArray) = withTimeout(120_000) {
    val args = listOf("10", "-3", "35")
    val sum = WasiTestsuiteCase("sum-p1.wasm", read("sum-p1.wasm"),
        WasiTestsuiteSpec(arguments = args, expectedStdout = "sum = 42\n", expectedStderr = ""))
    fun component(name: String) = Component.decode(read("$name.wasm"))
    val adapted = component("sum-p2")
    val independent = component("sync-p2")
    val async = component("async-p3")
    val collision = component("two-runs")
    val env = component("cli-env")
    val failure = component("run-with-err")
    val echo = component("http-service-echo")
    val proxy = component("kotlin-proxy")
    val runner = WasiTestsuiteRunner()
    val old = "wasi:cli/run@0.2.12"
    val latest = "wasi:cli/run@0.3.3"
    val mixed = "wasi:cli/run@0.3.0"
    val legacy = "wasi:cli/run@0.2.0"
    val handler = "wasi:http/handler@0.3.0"
    assertTrue(legacy in echo.exports && handler in echo.exports)
    assertTrue(legacy in failure.exports && mixed in failure.exports)
    assertTrue(setOf("wasi:cli/environment@0.2.4", "wasi:cli/environment@0.3.0").all { it in env.imports })

    suspend fun host(enabled: Boolean, reverse: Boolean) {
        val out = BufferWasiOutput()
        val err = BufferWasiOutput()
        val config = WasiConfig(arguments = listOf("sum-p2.wasm") + args, standardOutput = out, standardError = err)
        val api = WasiComponents(config, preview3 = enabled)
        suspend fun core() = runner.run(sum).requireSuccess()
        suspend fun commands() {
            assertEquals(0, api.run(adapted))
            assertEquals(0, api.run(independent))
            assertEquals("sum = 42\n", out.text())
            assertEquals("", err.text())
        }
        suspend fun mixedCommands() {
            assertEquals(0, api.run(collision, old))
            if (enabled) {
                assertFailsWith<ComponentLinkException> { api.run(collision) }
                assertEquals(1, api.run(collision, latest))
                assertEquals(0, api.run(async))
                assertFailsWith<ComponentLinkException> { api.run(failure) }
                assertEquals(1, api.run(failure, mixed))
                val host = WasiComponents(config.copy(arguments = listOf("cli-env.wasm", "a", "b", "42"),
                    environment = mapOf("foo" to "bar", "baz" to "42")))
                assertEquals(0, host.run(env, mixed))
            } else {
                assertEquals(0, api.run(collision))
                assertFailsWith<ComponentLinkException> { api.run(collision, latest) }
                assertFailsWith<ComponentLinkException> { api.run(async) }
                assertFailsWith<ComponentLinkException> { api.run(env, legacy) }
                assertFailsWith<ComponentLinkException> { api.httpService(echo, handler) }
            }
        }
        suspend fun http(component: Component, entry: String) {
            val service = api.httpService(component, entry)
            try {
                assertEquals(entry, service.entry)
                val response = service.handle(WasiHttpRequest("POST", "/echo", body = WasiHttpBody("same".encodeToByteArray())))
                assertEquals(200, response.status)
                assertEquals("same", response.body.readAll().decodeToString())
            } finally { service.close() }
        }

        val steps = listOf<suspend () -> Unit>(
            { core() }, { commands() }, { mixedCommands() },
            { http(proxy, "wasi:http/incoming-handler@0.2.9") },
            { if (enabled) http(echo, handler) },
        )
        for (step in if (reverse) steps.asReversed() else steps) step()
        assertEquals("sum = 42\n", out.text())
        assertEquals("", err.text())
        println("kwasm WASI compatibility preview3=$enabled reverse=$reverse passed")
    }
    host(enabled = false, reverse = false)
    host(enabled = true, reverse = true)
    host(enabled = true, reverse = false)
    host(enabled = false, reverse = true)
}

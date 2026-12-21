package io.heapy.kwasm.benchmarks.wasi

import io.heapy.kwasm.Store
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.component.captureSnapshot
import io.heapy.kwasm.component.restore
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.ByteArrayWasiInput
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.components.*

internal fun componentWorkload(kind: String, wasm: ByteArray): Workload =
    ComponentWorkload(kind, Component.decode(wasm))

private class ComponentWorkload(val kind: String, val component: Component) : Workload {
    private val payload = when (kind) {
        "http" -> ByteArray(4096) { it.toByte() }
        "http-large" -> ByteArray(256 * 1024 + 1) { (it xor (it ushr 16)).toByte() }
        else -> "Hello, world!".encodeToByteArray()
    }
    private var service: WasiHttpService? = null
    private var server: Store? = null

    private fun config() = WasiConfig(
        arguments = if (kind == "p2") arguments else emptyList(),
        standardInput = ByteArrayWasiInput(if (kind == "stream") payload else ByteArray(0)),
    )

    override suspend fun run() {
        if (kind == "http" || kind == "http-large") {
            val handler = service ?: run {
                val store = Store().also { server = it }
                WasiComponents().httpService(component, "wasi:http/handler@0.3.0", store).also { service = it }
            }
            val response = handler.handle(WasiHttpRequest("POST", "/echo", body = WasiHttpBody(payload)))
            check(response.status == 200 && response.body.readAll().contentEquals(payload))
            return
        }
        check(kind == "stream" || kind == "p2")
        val config = config()
        val entry = if (kind == "stream") "wasi:cli/run@0.3.0" else "wasi:cli/run@0.2.12"
        val store = Store()
        try {
            check(WasiComponents(config).run(component, entry, store) == 0)
            val out = config.standardOutput as BufferWasiOutput
            val err = config.standardError as BufferWasiOutput
            if (kind == "stream") check(out.bytes().contentEquals(payload) && err.bytes().contentEquals(payload))
            else check(out.text() == "sum = 42\n" && err.size == 0)
        } finally {
            store.cancel()
        }
    }

    override suspend fun snapshot(): Int {
        val original = WasiComponents(config()).linker().instantiate(component, Store(portable))
        try {
            val bytes = original.captureSnapshot()
            val restored = WasiComponents(config()).linker().restore(component, bytes, portable)
            try {
                check(restored.captureSnapshot().contentEquals(bytes))
                return bytes.size
            } finally {
                restored.close()
                restored.store.cancel()
            }
        } finally {
            original.close()
            original.store.cancel()
        }
    }

    override suspend fun close() {
        service?.close()
        server?.cancel()
    }
}

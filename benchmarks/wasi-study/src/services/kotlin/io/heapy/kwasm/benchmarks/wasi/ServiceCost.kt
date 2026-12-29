package io.heapy.kwasm.benchmarks.wasi

import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.binary.sha256
import io.heapy.kwasm.component.Component
import io.heapy.kwasm.wasi.FixedWasiClock
import io.heapy.kwasm.wasi.WasiConfig
import io.heapy.kwasm.wasi.WasiRandom
import io.heapy.kwasm.wasi.components.*

internal fun componentWorkload(kind: String, wasm: ByteArray): Workload =
    ServiceCost(kind, Component.decode(wasm))

/** Same two requests as the TCK service transfer, in a release host with no call observer. */
private class ServiceCost(kind: String, private val component: Component) : Workload {
    private val transfer = kind.substringAfter('-').also { require(it in listOf("live", "save", "restore")) }
    private val entry = when (kind.substringBefore('-')) {
        "p2" -> "wasi:http/incoming-handler@0.2.9"
        "p3" -> "wasi:http/handler@0.3.0"
        else -> error("unknown HTTP study $kind")
    }
    private val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 100_000_000L)
    private val first = "first".encodeToByteArray()
    private val second = "second request".encodeToByteArray()

    private fun host() = WasiComponents(
        WasiConfig(clock = FixedWasiClock(), random = WasiRandom { it.fill(23) }),
        insecureRandom = WasiRandom { it.fill(72) },
    )

    private suspend fun exchange(service: WasiHttpService, message: ByteArray) {
        val reply = service.handle(WasiHttpRequest("POST", "/echo", body = WasiHttpBody(message)))
        try {
            check(reply.status == 200)
            check(reply.body.readAll().contentEquals(message))
        } finally {
            reply.body.close()
        }
        service.awaitIdle()
    }

    private suspend fun transaction(proof: Boolean): Int {
        val store = Store(config)
        val image: ByteArray?
        val left: Long
        try {
            val service = host().httpService(component, entry, store)
            try {
                exchange(service, first)
                left = store.fuel
                check(left < config.initialFuel)
                image = if (transfer == "live") null else service.captureSnapshot()
                if (transfer != "restore") {
                    finish(service, left, proof)
                    if (proof && image != null) println("IMAGE ${sha256(image).toHexString()}")
                    return image?.size ?: 0
                }
            } finally {
                service.close()
            }
        } finally {
            store.cancel()
        }
        checkNotNull(image)
        val restored = host().restoreHttpService(component, image, entry, config)
        try {
            if (proof) check(restored.captureSnapshot().contentEquals(image))
            finish(restored, left, proof)
        } finally {
            restored.close()
        }
        if (proof) println("IMAGE ${sha256(image).toHexString()}")
        return image.size
    }

    private suspend fun finish(service: WasiHttpService, left: Long, proof: Boolean) {
        check(service.store.fuel == left)
        exchange(service, second)
        check(service.store.fuel < left)
        if (proof) {
            val result = sha256(service.captureSnapshot()).toHexString()
            println("FINAL $left ${service.store.fuel} $result")
        }
    }

    override suspend fun run() {
        transaction(proof = false)
    }

    override suspend fun snapshot(): Int = transaction(proof = true)
}

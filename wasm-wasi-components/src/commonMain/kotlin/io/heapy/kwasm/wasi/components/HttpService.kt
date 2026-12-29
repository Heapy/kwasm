package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.component.*
import io.heapy.kwasm.snapshot.SnapshotLimits
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// A response can keep reading guest resources after handle() has returned.
// Closing it on another coroutine must finish cleanup before a capture can start.
@OptIn(ExperimentalAtomicApi::class)
private class Exchanges {
    private val pending = AtomicInt(0)
    val release: () -> Unit = { check(pending.fetchAndAdd(-1) > 0) }

    fun begin(): Boolean {
        while (true) {
            val n = pending.load()
            if (n < 0 || n == Int.MAX_VALUE) return false
            if (pending.compareAndSet(n, n + 1)) return true
        }
    }

    suspend inline fun <T> idle(busy: () -> Nothing, action: () -> T): T {
        if (!pending.compareAndSet(0, -1)) busy()
        return try { action() } finally { pending.store(0) }
    }
}

/** A service owns one instance. Close each response body before capturing or closing the service. */
@ExperimentalKwasmApi
public class WasiHttpService internal constructor(
    public val entry: String,
    private val instance: ComponentInstance,
    private val http: WasiHttp,
    private val preview2: Boolean,
    private val ownsStore: Boolean,
) : WasiHttpHandler {
    public val store: Store get() = instance.store
    private val exchanges = if (store.config.canonicalizeNaNs) Exchanges() else null

    override suspend fun handle(request: WasiHttpRequest): WasiHttpResponse {
        val message = try {
            http.incoming(request)
        } catch (failure: Throwable) {
            request.body.close()
            throw failure
        }
        if (exchanges != null && !exchanges.begin()) {
            message.drop()
            throw SnapshotStateException("HTTP service is busy")
        }
        var reply: WasiHttpResponse? = null
        try {
            try {
                val result = if (preview2) {
                    val out = ResponseOut()
                    instance.call(entry, "handle", listOf(Incoming(message), out))
                    out.value ?: httpFailure("HTTP-response-incomplete")
                } else instance.call(entry, "handle", listOf(message)) as ComponentVariant
                val response = result.unwrapHttp() as HttpMessage
                try {
                    reply = response.response(exchanges?.release)
                } finally { response.drop() }
            } finally { message.drop() }
            return reply
        } catch (failure: Throwable) {
            // A failing request destructor can strand an already transferred response.
            if (reply == null) exchanges?.release?.invoke() else try {
                reply.body.close()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    /** Finish guest work that outlived the reply. Unlike capture this can consume fuel and suspend. */
    public suspend fun awaitIdle() {
        if (exchanges == null) instance.awaitIdle()
        else exchanges.idle({ error("HTTP service is busy") }) { instance.awaitIdle() }
    }

    /** Capture between requests. The source remains available after the snapshot. */
    public suspend fun captureSnapshot(
        hooks: HostSnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): ByteArray {
        val gate = exchanges ?: throw SnapshotStateException("HTTP snapshots require canonicalizeNaNs=true")
        return gate.idle({ throw SnapshotStateException("HTTP service is busy") }) {
            instance.captureSnapshot(http.snapshotHooks(hooks, limits), limits)
        }
    }

    public suspend fun close() {
        if (exchanges == null) shutdown()
        else exchanges.idle({ error("HTTP service is busy") }) { shutdown() }
    }

    private suspend fun shutdown() {
        if (!ownsStore) return instance.close()
        // A refused close leaves the service usable. Once disposal starts, always end the owned job.
        store.requireHostShutdownAllowed()
        try { instance.close() } finally { store.cancel() }
    }
}

/** Resolve the selected handler signature before starting any embedded module. */
@ExperimentalKwasmApi
public suspend fun WasiComponents.httpService(
    component: Component,
    entry: String? = null,
    store: Store? = null,
): WasiHttpService = openService(component, entry, ownsStore = store == null) { linker ->
    val target = store ?: Store()
    try {
        linker.instantiate(component, target)
    } catch (failure: Throwable) {
        if (store == null) target.cancel()
        throw failure
    }
}

/** Reattach the same handler to a fresh Store without running initializers or replaying a request. */
@ExperimentalKwasmApi
public suspend fun WasiComponents.restoreHttpService(
    component: Component,
    bytes: ByteArray,
    entry: String? = null,
    config: StoreConfig = StoreConfig(canonicalizeNaNs = true),
    hooks: HostSnapshotHooks? = null,
    limits: SnapshotLimits = SnapshotLimits(),
): WasiHttpService = openService(component, entry, ownsStore = true) { linker ->
    linker.restore(component, bytes, config, http.snapshotHooks(hooks, limits), limits)
}

private suspend fun WasiComponents.openService(
    component: Component,
    entry: String?,
    ownsStore: Boolean,
    open: suspend (ComponentLinker) -> ComponentInstance,
): WasiHttpService {
    val host = Host(this)
    val api = bindings(host)
    val eligible = component.exports.filter { key ->
        val name = component.exportName(key)?.implements ?: key
        val version = name.substringAfterLast('@', "")
        val supported = when (name.substringBeforeLast('@')) {
            "wasi:http/handler" -> if (preview3 && version in p3Handlers) "0.3.3" else null
            "wasi:http/incoming-handler" -> if (preview2 && version in p2Handlers) "0.2.12" else null
            else -> null
        } ?: return@filter false
        val owner = name.substringBeforeLast('@') + "@$supported"
        val signature = api.interfaces[owner]?.get("handle")?.signature ?: return@filter false
        component.exportSignature(key, "handle") == signature.replace("@$supported#", "@$version#")
    }
    val selected = entry ?: eligible.singleOrNull()
        ?: throw ComponentLinkException("expected one enabled WASI HTTP handler, found $eligible")
    if (selected !in eligible) throw ComponentLinkException("unavailable WASI HTTP handler '$selected'")
    val instance = open(host.linker(api, selected))
    val interfaceName = component.exportName(selected)?.implements ?: selected
    return WasiHttpService(selected, instance, http, interfaceName.startsWith("wasi:http/incoming-handler@"), ownsStore)
}

internal val p2Handlers = (0..12).map { "0.2.$it" }.toSet()
private val p3Handlers = (0..3).map { "0.3.$it" }.toSet()

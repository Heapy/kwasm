package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.component.*

/** A service owns one instance. Close each response body before closing the service. */
@ExperimentalKwasmApi
public class WasiHttpService internal constructor(
    public val entry: String,
    private val instance: ComponentInstance,
    private val http: WasiHttp,
    private val preview2: Boolean,
) : WasiHttpHandler {
    override suspend fun handle(request: WasiHttpRequest): WasiHttpResponse {
        val message = try {
            http.incoming(request)
        } catch (failure: Throwable) {
            request.body.close()
            throw failure
        }
        try {
            val result = if (preview2) {
                val out = ResponseOut()
                instance.call(entry, "handle", listOf(Incoming(message), out))
                out.value ?: httpFailure("HTTP-response-incomplete")
            } else instance.call(entry, "handle", listOf(message)) as ComponentVariant
            val response = result.unwrapHttp() as HttpMessage
            return try {
                response.response()
            } finally { response.drop() }
        } finally {
            message.drop()
        }
    }

    public suspend fun close() { instance.close() }
}

/** Resolve the selected handler signature before starting any embedded module. */
@ExperimentalKwasmApi
public suspend fun WasiComponents.httpService(
    component: Component,
    entry: String? = null,
    store: Store = Store(),
): WasiHttpService {
    val api = bindings()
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
    val instance = ComponentLinker().also(api::install).instantiate(component, store)
    val interfaceName = component.exportName(selected)?.implements ?: selected
    return WasiHttpService(selected, instance, http, interfaceName.startsWith("wasi:http/incoming-handler@"))
}

private val p2Handlers = (0..12).map { "0.2.$it" }.toSet()
private val p3Handlers = (0..3).map { "0.3.$it" }.toSet()

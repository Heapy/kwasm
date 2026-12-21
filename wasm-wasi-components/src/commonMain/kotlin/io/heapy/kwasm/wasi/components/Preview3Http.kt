package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.component.ComponentStream

private val ComponentResource.message get() = this as HttpMessage

internal fun Host.preview3Http(b: WasiBindings) {
    val http = services.http
    P3HttpClient(b).send { http.dispatch(it.message, http.client) }
    P3HttpHandler(b).handle { http.dispatch(it.message, http.next) }
    P3HttpTypes(b).apply {
        constructorFields { HttpFields(http) }
        fieldsFromList { fieldsOp { HttpFields(http).load(it) } }
        fieldsAppend { f, n, v -> fieldsOp { f.fields.change(n, listOf(v), append = true) } }
        fieldsSet { f, n, values -> fieldsOp { f.fields.change(n, values) } }
        fieldsGet { f, n -> f.fields.get(n) }
        fieldsHas { f, n -> f.fields.has(n) }
        fieldsGetAndDelete { f, n -> fieldsOp { f.fields.take(n) } }
        fieldsDelete { f, n -> fieldsOp { f.fields.delete(n) } }
        fieldsCopyAll { it.fields.wire() }
        fieldsClone { it.fields.copy() }

        constructorRequestOptions { HttpOptions() }
        requestOptionsClone { it.options.copy() }
        requestOptionsGetConnectTimeout { option(it.options.values.connect?.toLong()) }
        requestOptionsGetFirstByteTimeout { option(it.options.values.firstByte?.toLong()) }
        requestOptionsGetBetweenBytesTimeout { option(it.options.values.betweenBytes?.toLong()) }
        requestOptionsSetConnectTimeout { o, t -> o.options.set(o.options.values.copy(connect = t.duration())) }
        requestOptionsSetFirstByteTimeout { o, t -> o.options.set(o.options.values.copy(firstByte = t.duration())) }
        requestOptionsSetBetweenBytesTimeout { o, t -> o.options.set(o.options.values.copy(betweenBytes = t.duration())) }

        requestNew { h, contents, trailers, options ->
            val timeouts = options.value as? HttpOptions
            try {
                HttpMessage(http, h.fields, true, guestBody(contents.value as? ComponentStream, trailers),
                    timeouts?.values).pair()
            } finally { timeouts?.drop() }
        }
        requestGetOptions { option(it.message.optionsView()) }
        requestGetHeaders { it.message.headers.copy(frozen = true) }
        requestGetMethod { methodValue(it.message.head.method) }
        requestGetPathWithQuery { option(it.message.head.path) }
        requestGetScheme { option(it.message.head.scheme?.let(::schemeValue)) }
        requestGetAuthority { option(it.message.head.authority) }
        requestSetMethod { r, m -> r.message.head.assignMethod(m) }
        requestSetPathWithQuery { r, p -> r.message.head.assignPath(p) }
        requestSetScheme { r, s -> r.message.head.assignScheme(s) }
        requestSetAuthority { r, a -> r.message.head.assignAuthority(a) }
        requestConsumeBody { r, f -> r.message.consumeBody(f) }

        responseNew { h, contents, trailers ->
            HttpMessage(http, h.fields, false, guestBody(contents.value as? ComponentStream, trailers)).pair()
        }
        responseGetHeaders { it.message.headers.copy(frozen = true) }
        responseGetStatusCode { it.message.head.status }
        responseSetStatusCode { r, code -> r.message.head.assignStatus(code) }
        responseConsumeBody { r, f -> r.message.consumeBody(f) }
    }
}

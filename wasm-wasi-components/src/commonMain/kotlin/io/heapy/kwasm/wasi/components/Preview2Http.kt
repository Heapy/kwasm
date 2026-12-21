package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.component.ComponentVariant

private val ComponentResource.incoming get() = this as Incoming
private val ComponentResource.outgoing get() = this as Outgoing
private val ComponentResource.future get() = this as HttpFuture

private suspend fun ComponentResource.transferFields(): HttpFields =
    try { fields.copy() } finally { drop() }

internal fun Host.preview2Http(b: WasiBindings) {
    val http = services.http
    P2HttpIncomingHandler(b).handle { request, out ->
        try {
            (out as ResponseOut).set(http.dispatch(request.incoming.message, http.next))
        } finally { request.drop() }
    }
    P2HttpOutgoingHandler(b).handle { request, options ->
        val message = request.outgoing.move(options.value as? HttpOptions)
        ok(HttpFuture().start(message::drop) {
            val result = http.dispatch(message, http.client)
            if (result.case == "ok") ok(Incoming(result.value as HttpMessage)) else result
        })
    }
    P2HttpTypes(b).apply {
        constructorFields { HttpFields(http) }
        fieldsFromList { fieldsOp(true) { HttpFields(http).load(it) } }
        fieldsAppend { f, n, v -> fieldsOp(true) { f.fields.change(n, listOf(v), append = true) } }
        fieldsSet { f, n, values -> fieldsOp(true) { f.fields.change(n, values) } }
        fieldsGet { f, n -> f.fields.get(n) }
        fieldsHas { f, n -> f.fields.has(n) }
        fieldsDelete { f, n -> fieldsOp(true) { f.fields.delete(n) } }
        fieldsEntries { it.fields.wire() }
        fieldsClone { it.fields.copy() }

        constructorRequestOptions { HttpOptions() }
        requestOptionsConnectTimeout { option(it.options.values.connect?.toLong()) }
        requestOptionsFirstByteTimeout { option(it.options.values.firstByte?.toLong()) }
        requestOptionsBetweenBytesTimeout { option(it.options.values.betweenBytes?.toLong()) }
        requestOptionsSetConnectTimeout { o, t -> o.options.set(o.options.values.copy(connect = t.duration()), true) }
        requestOptionsSetFirstByteTimeout { o, t -> o.options.set(o.options.values.copy(firstByte = t.duration()), true) }
        requestOptionsSetBetweenBytesTimeout { o, t -> o.options.set(o.options.values.copy(betweenBytes = t.duration()), true) }

        incomingRequestHeaders { it.incoming.message.headers.copy(true, it.incoming.child()) }
        incomingRequestMethod { methodValue(it.incoming.message.head.method) }
        incomingRequestPathWithQuery { option(it.incoming.message.head.path) }
        incomingRequestScheme { option(it.incoming.message.head.scheme?.let(::schemeValue)) }
        incomingRequestAuthority { option(it.incoming.message.head.authority) }
        incomingRequestConsume { it.incoming.consume() }
        incomingResponseHeaders { it.incoming.message.headers.copy(true, it.incoming.child()) }
        incomingResponseStatus { it.incoming.message.head.status }
        incomingResponseConsume { it.incoming.consume() }
        incomingBodyStream { (it as IncomingBody).open(transferLimit) }
        incomingBodyFinish { (it as IncomingBody).finish(http) }

        constructorOutgoingRequest { Outgoing(http, it.transferFields(), request = true) }
        outgoingRequestHeaders { it.outgoing.headers.copy(true, it.outgoing.child()) }
        outgoingRequestMethod { methodValue(it.outgoing.head.method) }
        outgoingRequestPathWithQuery { option(it.outgoing.head.path) }
        outgoingRequestScheme { option(it.outgoing.head.scheme?.let(::schemeValue)) }
        outgoingRequestAuthority { option(it.outgoing.head.authority) }
        outgoingRequestSetMethod { r, m -> r.outgoing.head.assignMethod(m) }
        outgoingRequestSetPathWithQuery { r, p -> r.outgoing.head.assignPath(p) }
        outgoingRequestSetScheme { r, s -> r.outgoing.head.assignScheme(s) }
        outgoingRequestSetAuthority { r, a -> r.outgoing.head.assignAuthority(a) }
        outgoingRequestBody { it.outgoing.body() }

        constructorOutgoingResponse { Outgoing(http, it.transferFields(), request = false) }
        outgoingResponseHeaders { it.outgoing.headers.copy(true, it.outgoing.child()) }
        outgoingResponseStatusCode { it.outgoing.head.status }
        outgoingResponseSetStatusCode { r, code -> r.outgoing.head.assignStatus(code) }
        outgoingResponseBody { it.outgoing.body() }
        outgoingBodyWrite { (it as OutgoingBody).open(transferLimit) }
        outgoingBodyFinish { body, trailers ->
            val fields = trailers.value as? HttpFields
            try { (body as OutgoingBody).finish(fields) } finally { fields?.drop() }
        }
        responseOutparamSet { param, response ->
            val result = if (response.case == "err") response else ok((response.value as Outgoing).move())
            (param as ResponseOut).set(result)
        }
        futureIncomingResponseGet { it.future.get() }
        futureIncomingResponseSubscribe { it.future.subscribe() }
        futureTrailersGet { it.future.get() }
        futureTrailersSubscribe { it.future.subscribe() }
        httpErrorCode { option(((it as IoFailure).cause as? WasiHttpException)?.error) }
    }
}

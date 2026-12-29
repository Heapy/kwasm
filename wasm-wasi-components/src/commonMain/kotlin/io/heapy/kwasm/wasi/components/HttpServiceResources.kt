package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.component.ComponentResourceHooks
import io.heapy.kwasm.snapshot.CheckpointReader
import io.heapy.kwasm.snapshot.CheckpointWriter
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.wasi.WasiSnapshotResourceHooks

internal fun WasiHttp.snapshotHooks(host: HostSnapshotHooks?, limits: SnapshotLimits): ComponentResourceHooks {
    val resources = HttpResources(this, limits.maxExternKeyBytes, host as? ComponentResourceHooks)
    return if (host is WasiSnapshotResourceHooks) WithWasi(resources, host) else resources
}

private class WithWasi(resources: ComponentResourceHooks, files: WasiSnapshotResourceHooks) :
    ComponentResourceHooks by resources, WasiSnapshotResourceHooks by files

/** A Preview 2 guest may keep an owned request handle and read its head after consuming the body. */
private class HttpResources(
    private val http: WasiHttp,
    private val maximum: Int,
    private val host: ComponentResourceHooks?,
) : ComponentResourceHooks {
    private companion object {
        val requests = p2Handlers.map { "wasi:http/types@$it#incoming-request" }.toSet()
    }

    override fun externalize(type: String, resource: ComponentResource): ByteArray? {
        if (type !in requests) return host?.externalize(type, resource)
        if (resource !is Incoming || resource.hasChildren || resource.message.hasBody) {
            throw SnapshotStateException("HTTP request still has a body or child handles")
        }
        val head = resource.message.head
        val entries = resource.message.headers.list()
        return CheckpointWriter(maximum.toLong()).apply {
            flag(resource.consumed)
            text(head.method)
            fun optional(value: String?) {
                flag(value != null)
                if (value != null) text(value)
            }
            optional(head.path)
            optional(head.scheme)
            optional(head.authority)
            int(entries.size)
            for ((name, value) in entries) {
                text(name)
                blob(value)
            }
        }.bytes()
    }

    override fun rehydrate(type: String, key: ByteArray): ComponentResource? {
        if (type !in requests) return host?.rehydrate(type, key)
        if (key.size > maximum) throw SnapshotFormatException("oversized HTTP request")
        with(CheckpointReader(key)) {
            val consumed = flag()
            val method = text()
            fun optional() = if (flag()) text() else null
            val path = optional()
            val scheme = optional()
            val authority = optional()
            val entries = List(count(http.maxHeaderBytes / 5, 9)) { text() to blob() }
            end()
            try {
                val head = HttpHead().apply { load(WasiHttpRequest(method, path, scheme, authority)) }
                val headers = HttpFields(http).loadHost(entries, request = true)
                return Incoming(HttpMessage(http, headers, true, source = null, head = head), consumed)
            } catch (_: WasiHttpException) {
                throw SnapshotFormatException("invalid HTTP request head")
            }
        }
    }
}

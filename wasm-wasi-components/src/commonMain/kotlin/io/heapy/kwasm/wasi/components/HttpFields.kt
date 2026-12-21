package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentResource
import io.heapy.kwasm.component.ComponentVariant

internal fun token(s: String) = s.isNotEmpty() &&
    s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~" }

private class HeaderError(val code: String) : Exception(code)

internal fun fieldsOp(preview2: Boolean = false, block: () -> Any?): ComponentVariant = try {
    ok(block())
} catch (e: HeaderError) {
    err(ComponentVariant(if (preview2 && e.code == "size-exceeded") "forbidden" else e.code))
}

internal class HttpFields(
    private val http: WasiHttp,
    private val frozen: Boolean = false,
    private val entries: MutableList<Pair<String, ByteArray>> = mutableListOf(),
    private var onDrop: (() -> Unit)? = null,
) : ComponentResource {
    private var bytes = entries.sumOf { it.first.length + it.second.size + 4 }

    private fun matches(a: String, b: String) = a.equals(b, ignoreCase = true)
    fun has(name: String): Boolean = token(name) && entries.any { matches(it.first, name) }
    fun get(name: String): List<ByteArray> = if (!token(name)) emptyList()
        else entries.filter { matches(it.first, name) }.map { it.second.copyOf() }

    /** Validate and account for the complete replacement before changing any entry. */
    fun change(name: String, values: List<ByteArray>, append: Boolean = false) {
        if (frozen) throw HeaderError("immutable")
        if (!token(name) || values.any { value -> value.any {
                val n = it.toInt() and 255
                n == 127 || n < 32 && n != 9
            } }) throw HeaderError("invalid-syntax")
        if (http.forbiddenHeaders.any { matches(it, name) }) throw HeaderError("forbidden")
        val removed = if (append) 0 else entries.sumOf {
            if (matches(it.first, name)) it.first.length + it.second.size + 4 else 0
        }
        val added = values.sumOf { name.length.toLong() + it.size + 4 }
        if (bytes - removed + added > http.maxHeaderBytes) throw HeaderError("size-exceeded")
        if (!append) entries.removeAll { matches(it.first, name) }
        val spelling = entries.firstOrNull { matches(it.first, name) }?.first ?: name
        for (value in values) entries.add(spelling to value.copyOf())
        bytes = bytes - removed + added.toInt()
    }

    fun delete(name: String) = change(name, emptyList())
    fun take(name: String) = get(name).also { delete(name) }

    fun list(): WasiHttpFields = entries.map { it.first to it.second.copyOf() }
    fun wire(): List<List<Any?>> = entries.map { listOf(it.first, it.second.copyOf()) }
    fun copy(frozen: Boolean = false, release: (() -> Unit)? = null) =
        HttpFields(http, frozen, entries.toMutableList(), release)

    override suspend fun drop() {
        onDrop?.invoke()
        onDrop = null
    }

    fun load(items: List<List<Any?>>): HttpFields = apply {
        for (item in items) change(item[0] as String, listOf(item[1] as ByteArray), append = true)
    }

    fun loadHost(items: WasiHttpFields, request: Boolean, trailers: Boolean = false): HttpFields = apply {
        try {
            for ((name, value) in items) change(name, listOf(value), append = true)
        } catch (e: HeaderError) {
            if (e.code != "size-exceeded") httpFailure("HTTP-protocol-error")
            val kind = if (request) "request" else "response"
            val section = if (trailers) "trailer" else "header"
            httpFailure("HTTP-$kind-$section-section-size", option(http.maxHeaderBytes))
        }
    }

    fun contentLength(): Long? {
        val lengths = get("content-length")
        if (lengths.isEmpty()) return null
        val s = lengths.first().decodeToString().trim(' ', '\t')
        if (lengths.size != 1 || s.any { it !in '0'..'9' }) httpFailure("HTTP-protocol-error")
        return s.toLongOrNull() ?: httpFailure("HTTP-protocol-error")
    }
}

internal class HttpOptions(
    var values: WasiHttpOptions = WasiHttpOptions(),
    private val frozen: Boolean = false,
    private var release: (() -> Unit)? = null,
) : ComponentResource {
    fun copy() = HttpOptions(values)

    override suspend fun drop() {
        release?.invoke()
        release = null
    }

    fun set(value: WasiHttpOptions, preview2: Boolean = false): ComponentVariant {
        if (frozen) return if (preview2) err() else err(ComponentVariant("immutable"))
        values = value
        return ok()
    }
}

internal fun ComponentVariant.duration(): ULong? = (value as? Long)?.toULong()
internal val ComponentResource.fields get() = this as HttpFields
internal val ComponentResource.options get() = this as HttpOptions

package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentVariant

private val methods = setOf("GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH")
private const val URI_CHARS = "-._~%!$&'()*+,;="

private fun Char.alpha() = this in 'A'..'Z' || this in 'a'..'z'
private fun Char.uri() = alpha() || this in '0'..'9' || this in URI_CHARS

private fun validAuthority(s: String): Boolean {
    if (s.count { it == '@' } > 1 || s.substringBefore('@', "").any { !it.uri() && it != ':' }) return false
    val endpoint = s.substringAfter('@')
    val remainder = if (endpoint.startsWith('[')) {
        val literal = endpoint.substringAfter('[').substringBefore(']')
        if (']' !in endpoint || ':' !in literal ||
            try { numericAddress(literal) == null } catch (_: NetworkError) { true }) return false
        endpoint.substringAfter(']')
    } else {
        val host = endpoint.substringBefore(':')
        if (host.isEmpty() || host.any { !it.uri() }) return false
        endpoint.substring(host.length)
    }
    if (remainder.isEmpty()) return true
    if (!remainder.startsWith(':')) return false
    val port = remainder.drop(1)
    return port.all { it in '0'..'9' } && port.toIntOrNull() in 0..65535
}

internal fun methodValue(method: String) = if (method in methods) ComponentVariant(method.lowercase())
else ComponentVariant("other", method)

internal fun schemeValue(scheme: String): ComponentVariant = when (scheme.lowercase()) {
    "http", "https" -> ComponentVariant(scheme.uppercase())
    else -> ComponentVariant("other", scheme)
}

internal class HttpHead {
    var method = "GET"
        private set
    var path: String? = null
        private set
    var scheme: String? = null
        private set
    var authority: String? = null
        private set
    var status = 200
        private set

    fun assignMethod(value: ComponentVariant): ComponentVariant {
        val m = if (value.case == "other") value.value as String else value.case.uppercase()
        if (!token(m)) return err()
        method = m
        return ok()
    }

    fun assignPath(value: ComponentVariant): ComponentVariant {
        val p = value.value as? String
        if (p != null && p.any { !it.uri() && it !in ":@/?" && it.code < 128 }) return err()
        path = p?.ifEmpty { "/" }
        return ok()
    }

    fun assignScheme(value: ComponentVariant): ComponentVariant {
        val v = value.value as? ComponentVariant
        val s = if (v?.case == "other") v.value as String else v?.case?.lowercase()
        if (s != null && (s.firstOrNull()?.alpha() != true ||
                s.any { !it.alpha() && it !in '0'..'9' && it !in "+-." })) return err()
        scheme = s
        return ok()
    }

    fun assignAuthority(value: ComponentVariant): ComponentVariant {
        val a = value.value as? String
        if (a != null && !validAuthority(a)) return err()
        authority = a
        return ok()
    }

    fun assignStatus(code: Int): ComponentVariant {
        if (code !in 100..599) return err()
        status = code
        return ok()
    }

    fun load(request: WasiHttpRequest) {
        if (assignMethod(methodValue(request.method)).case == "err") httpFailure("HTTP-request-method-invalid")
        if (assignPath(option(request.pathWithQuery)).case == "err" ||
            assignScheme(option(request.scheme?.let(::schemeValue))).case == "err" ||
            assignAuthority(option(request.authority)).case == "err") httpFailure("HTTP-request-URI-invalid")
        checkTarget()
    }

    fun checkTarget() {
        if (scheme?.lowercase() in listOf("http", "https") && authority == null) httpFailure("HTTP-request-URI-invalid")
    }
}

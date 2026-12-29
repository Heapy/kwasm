package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.component.ComponentRecord
import io.heapy.kwasm.component.ComponentVariant
import kotlinx.coroutines.withTimeoutOrNull

@ExperimentalKwasmApi
public enum class SocketUse { TcpBind, TcpConnect, TcpAccept, UdpBind, UdpSend, UdpReceive }

/** Numeric IP address. IPv4 uses four octets and IPv6 uses eight 16-bit words. */
@ExperimentalKwasmApi
public data class WasiAddress(
    public val ip: List<Int>,
    public val port: Int = 0,
    public val scope: Int = 0,
    public val flow: Int = 0,
) {
    init {
        require(ip.size == 4 && ip.all { it in 0..255 } || ip.size == 8 && ip.all { it in 0..65535 })
        require(port in 0..65535)
    }

    public val ipv6: Boolean get() = ip.size == 8
    public val loopback: Boolean get() = if (ipv6) ip == v6 else ip.first() == 127
    internal val unspecified get() = ip.all { it == 0 }
    internal val mapped get() = ipv6 && ip.take(5).all { it == 0 } && ip[5] == 65535
    internal val unicast get() = if (ipv6) ip[0] < 0xff00 && !mapped else
        ip[0] !in 224..239 && !ip.all { it == 255 }
    internal val family get() = if (ipv6) "ipv6" else "ipv4"

    internal fun variant(): ComponentVariant = ComponentVariant(family, if (ipv6) {
        ComponentRecord("port" to port, "flow-info" to flow, "address" to ip, "scope-id" to scope)
    } else {
        ComponentRecord("port" to port, "address" to ip)
    })

    internal fun bytes(): ByteArray = if (ipv6) {
        ByteArray(16) { (ip[it / 2] ushr (if (it % 2 == 0) 8 else 0)).toByte() }
    } else ByteArray(4) { ip[it].toByte() }

    public companion object {
        private val v4 = listOf(127, 0, 0, 1)
        private val v6 = listOf(0, 0, 0, 0, 0, 0, 0, 1)
        public fun localhost(port: Int, ipv6: Boolean = false): WasiAddress = WasiAddress(if (ipv6) v6 else v4, port)

        internal fun from(value: ComponentVariant): WasiAddress {
            val r = value.value as ComponentRecord
            return WasiAddress((r["address"] as List<*>).map { it as Int }, r["port"] as Int,
                r.fields["scope-id"] as? Int ?: 0, r.fields["flow-info"] as? Int ?: 0)
        }

        internal fun from(bytes: ByteArray, port: Int, scope: Int = 0): WasiAddress {
            fun u(i: Int) = bytes[i].toInt() and 255
            return WasiAddress(if (bytes.size == 4) List(4, ::u) else
                List(8) { u(2 * it) * 256 + u(2 * it + 1) }, port, scope)
        }
    }
}

/**
 * Explicit grant. The default grant confines both peers to loopback and uses no system resolver.
 * [allow] can narrow it further. Set [localOnly] to false only with a suitable address policy.
 * The resolver receives an ASCII domain name and returns numeric addresses in preference order.
 */
@ExperimentalKwasmApi
public class WasiNetwork(
    public val localOnly: Boolean = true,
    public val allow: (SocketUse, WasiAddress) -> Boolean = { _, _ -> true },
    public val lookup: suspend (String) -> List<WasiAddress> = { name ->
        if (name == "localhost") listOf(WasiAddress.localhost(0), WasiAddress.localhost(0, true)) else emptyList()
    },
    public val timeoutMillis: Long = 30_000,
    public val maxSockets: Int = 128,
) {
    init {
        require(timeoutMillis > 0 && maxSockets >= 0)
    }

    internal fun check(use: SocketUse, address: WasiAddress) {
        if (localOnly && !address.loopback) {
            if (use == SocketUse.TcpBind || use == SocketUse.UdpBind) netFail("address-not-bindable")
            netFail("access-denied")
        }
        if (!allow(use, address)) netFail("access-denied")
    }

    internal fun resolver(name: String): suspend () -> List<ComponentVariant> {
        if (name.isEmpty() || name.length > 1024 || '\u0000' in name) netFail("invalid-argument")
        val literal = numericAddress(name)
        if (literal != null) return { addresses(listOf(literal)) }
        val ascii = asciiDomain(name.removeSuffix(".").lowercase()) ?: netFail("invalid-argument")
        if (ascii.length !in 1..253 || ascii.split('.').any { label ->
                label.length !in 1..63 || label.first() == '-' || label.last() == '-' ||
                    label.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }
            }) netFail("invalid-argument")
        return {
            addresses(withTimeoutOrNull(timeoutMillis) { lookup(ascii) } ?: netFail("temporary-resolver-failure"))
        }
    }

    internal suspend fun resolve(name: String): List<ComponentVariant> = resolver(name)()

    private fun addresses(answers: List<WasiAddress>): List<ComponentVariant> {
        return answers.map {
            if (it.mapped) ComponentVariant("ipv4", WasiAddress.from(it.bytes().copyOfRange(12, 16), 0).ip)
            else ComponentVariant(it.family, it.ip)
        }.distinct().ifEmpty { netFail("name-unresolvable") }
    }
}

internal class NetworkError(val code: String) : Exception(code)
internal fun netFail(code: String): Nothing = throw NetworkError(code)

internal expect fun numericAddress(text: String): WasiAddress?
internal expect fun asciiDomain(name: String): String?
internal expect fun openSocket(tcp: Boolean, ipv6: Boolean): SocketIO

/** Null from a non-blocking transfer means retry. An empty TCP read means FIN. */
internal interface SocketIO {
    val local: WasiAddress
    fun bind(address: WasiAddress)
    fun listen(backlog: Int)
    fun accept(): Pair<SocketIO, WasiAddress>?
    fun connect(address: WasiAddress): Boolean
    fun finishConnect(): Boolean
    fun ready(write: Boolean): Boolean
    fun read(maximum: Int): ByteArray?
    fun write(data: ByteArray): Int?
    fun shutdown(write: Boolean)
    fun send(data: ByteArray, address: WasiAddress): Boolean
    fun receive(): Pair<ByteArray, WasiAddress>?
    fun option(key: SocketOption, value: Long)
    fun close()
}

internal enum class SocketOption(val initial: Long) {
    KeepAlive(0), Idle(7200_000_000_000L), Interval(75_000_000_000L), Count(9), Hop(64),
    Receive(65_536), Send(65_536), Backlog(128)
}

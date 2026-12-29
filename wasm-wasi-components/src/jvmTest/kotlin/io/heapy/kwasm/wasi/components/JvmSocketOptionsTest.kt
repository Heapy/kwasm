package io.heapy.kwasm.wasi.components

import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals

class JvmSocketOptionsTest {
    @Test
    fun supportedKeepAliveOptionsReachTheUnderlyingChannel() {
        SocketChannel.open().use { channel ->
            val socket = JvmSocket(channel)
            for ((key, name, n) in listOf(
                Triple(SocketOption.Idle, "TCP_KEEPIDLE", 15),
                Triple(SocketOption.Interval, "TCP_KEEPINTERVAL", 11),
                Triple(SocketOption.Count, "TCP_KEEPCOUNT", 4),
            )) {
                val option = channel.supportedOptions().singleOrNull { it.name() == name } ?: continue
                socket.option(key, if (key == SocketOption.Count) n.toLong() else n * 1_000_000_000L)
                assertEquals<Any?>(n, channel.getOption(option), name)
            }
        }
    }
}

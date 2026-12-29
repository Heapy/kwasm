package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.snapshot.CheckpointReader
import io.heapy.kwasm.snapshot.CheckpointWriter
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotParticipant
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.binary.sha256
import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*

internal class StandardSink(fd: Int, private val output: WasiOutput, limit: Int) : ComponentByteSink {
    override val id = "wasi:cli@0.3.3/$fd"
    override val maximum = minOf(limit, 65536)

    override suspend fun write(bytes: ByteArray): Int = output.write(bytes).also {
        if (it !in 1..bytes.size) throw WasiFileSystemException(WasiErrno.IO)
    }

    override fun failure(error: Exception): String = cliFailure(error).value as String
}

internal class ResumableTimer(
    private val host: Host,
    private val absolute: Boolean,
    private val direct: ComponentFunction,
) : ResumableComponentFunction {
    override suspend fun call(arguments: List<Any?>): Any? = direct.call(arguments)

    override fun begin(arguments: List<Any?>): ComponentOperation {
        val n = (arguments.single() as Long).toULong()
        return Waiting(if (absolute) remaining(n, host.now(1)) else n)
    }

    override fun restore(payload: ByteArray): ComponentOperation {
        val input = CheckpointReader(payload)
        val duration = input.long().toULong()
        input.end()
        return Waiting(duration)
    }

    /** Monotonic origins are host-local. Time spent in transit does not count towards the wait. */
    private inner class Waiting(val duration: ULong) : ComponentOperation {
        private var start: ULong? = null

        override suspend fun resume() {
            start = host.now(1)
            host.services.sleep(duration)
        }

        override fun capture(): ByteArray {
            val elapsed = start?.let { remaining(host.now(1), it) } ?: 0uL
            return CheckpointWriter(8).apply { long(remaining(duration, elapsed).toLong()) }.bytes()
        }
    }
}

/** Capabilities come from the target host. Serialized keys can only select resources it already granted. */
internal class WasiComponentState(private val host: Host, private val handler: String? = null) : HostSnapshotParticipant {
    override val id = if (handler == null) "wasi:component-host/v1" else "wasi:http-service/v1"
    private val services = host.services
    private val config = host.config

    private fun policy(): ByteArray {
        val http = services.http
        if ((services.network != null || http.client != null || http.next != null) && services.servicePolicy.isNullOrBlank()) {
            throw SnapshotStateException("external network or HTTP services need a servicePolicy identity")
        }
        val out = CheckpointWriter(MAX_STATE)
        with(out) {
            if (handler != null) text(handler)
            flag(services.preview2)
            flag(services.preview3)
            flag(services.workingDirectory != null)
            text(services.workingDirectory.orEmpty())
            WasiTerminal.entries.forEach { flag(it in services.terminals) }
            flag(services.network != null)
            services.network?.let { network ->
                flag(network.localOnly)
                int(network.maxSockets)
                long(network.timeoutMillis)
            }
            flag(http.client != null)
            flag(http.next != null)
            text(services.servicePolicy.orEmpty())
            int(http.maxHeaderBytes)
            int(http.maxBodyBytes)
            int(http.forbiddenHeaders.size)
            http.forbiddenHeaders.sorted().forEach { text(it) }
            int(config.arguments.size)
            config.arguments.forEach { text(it) }
            int(config.environment.size)
            for ((name, value) in config.environment) {
                text(name)
                text(value)
            }
            int(config.limits.maxDescriptors)
            int(config.limits.maxTransferBytes)
            int(config.limits.maxPathBytes)
            int(config.limits.maxIovecs)
            int(config.limits.maxPollSubscriptions)
            int(config.preopens.size)
            for (preopen in config.preopens) {
                text(preopen.guestPath)
                long(preopen.rightsBase.toLong())
                long(preopen.rightsInheriting.toLong())
            }
            flag(config.standardOutput === config.standardError)
        }
        return sha256(out.bytes())
    }

    override fun capture(hooks: HostSnapshotHooks?): ByteArray {
        if (host.descriptors != 0) throw SnapshotStateException("live file descriptors require a component descriptor codec")
        val resources = hooks as? WasiSnapshotResourceHooks
        val out = CheckpointWriter(MAX_STATE)
        with(out) {
            blob(policy())
            flag(host.seed != null)
            host.seed?.forEach(::long)
            val input = config.standardInput
            flag(input is ByteArrayWasiInput)
            if (input is ByteArrayWasiInput) blob(input.unreadBytes())
            else blob(resources?.externalizeInput(0, input) ?: missing(0), MAX_KEY)
            fun output(fd: Int, stream: WasiOutput) {
                flag(stream is BufferWasiOutput)
                if (stream is BufferWasiOutput) blob(stream.bytes())
                else blob(resources?.externalizeOutput(fd, stream) ?: missing(fd), MAX_KEY)
            }
            output(1, config.standardOutput)
            if (config.standardOutput !== config.standardError) output(2, config.standardError)
            for ((index, preopen) in config.preopens.withIndex()) {
                val fd = index + 3
                blob(resources?.externalizeDirectory(fd, preopen.directory) ?: missing(fd), MAX_KEY)
            }
        }
        return out.bytes()
    }

    override fun prepareRestore(payload: ByteArray, hooks: HostSnapshotHooks?): HostSnapshotRestore {
        val resources = hooks as? WasiSnapshotResourceHooks
        val data = CheckpointReader(payload)
        data.expect(policy(), "WASI capabilities, limits or process configuration")
        val seed = if (data.flag()) listOf(data.long(), data.long()) else null
        val updates = mutableListOf<HostSnapshotRestore>()
        val input = config.standardInput
        if (data.flag()) {
            if (input !is ByteArrayWasiInput) missing(0)
            updates.add(input.prepareUnread(data.blob()))
        } else if (resources?.rehydrateInput(0, data.blob(MAX_KEY)) !== input) missing(0)
        fun output(fd: Int, stream: WasiOutput) {
            if (data.flag()) {
                if (stream !is BufferWasiOutput) missing(fd)
                updates.add(stream.prepareBytes(data.blob()))
            } else if (resources?.rehydrateOutput(fd, data.blob(MAX_KEY)) !== stream) missing(fd)
        }
        output(1, config.standardOutput)
        if (config.standardOutput !== config.standardError) output(2, config.standardError)
        for ((index, preopen) in config.preopens.withIndex()) {
            val fd = index + 3
            if (resources?.rehydrateDirectory(fd, data.blob(MAX_KEY)) !== preopen.directory) missing(fd)
        }
        data.end()
        return HostSnapshotRestore {
            updates.forEach { it.commit() }
            host.seed = seed
        }
    }

    private fun missing(fd: Int): Nothing = throw SnapshotStateException("no authorized WASI resource hook for fd $fd")

    private companion object {
        const val MAX_STATE = 64L * 1024 * 1024
        const val MAX_KEY = 1024 * 1024
    }
}

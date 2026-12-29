package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.Store
import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.delay

@ExperimentalKwasmApi
public enum class WasiTerminal { Input, Output, Error }

/** Capabilities and services granted to one graph of WASI components. */
@ExperimentalKwasmApi
public class WasiComponents(
    public val config: WasiConfig = WasiConfig(),
    public val workingDirectory: String? = null,
    public val terminals: Set<WasiTerminal> = emptySet(),
    public val insecureRandom: WasiRandom = KotlinWasiRandom(),
    public val sleep: suspend (ULong) -> Unit = { nanos ->
        if (nanos != 0uL) delay(((nanos - 1uL) / 1_000_000uL + 1uL).toLong())
    },
    public val http: WasiHttp = WasiHttp(),
    public val network: WasiNetwork? = null,
    public val preview2: Boolean = true,
    public val preview3: Boolean = true,
    /** Host-defined identity for the authorized network and HTTP policy on both sides of a transfer. */
    public val servicePolicy: String? = null,
) {
    private var observer: ((String) -> Unit)? = null

    /** Future linkers report entry to the resolved provider operation. Restores do not replay the event. */
    @InternalKwasmApi
    public fun observeCalls(action: (String) -> Unit): WasiComponents = apply { observer = action }

    public fun linker(): ComponentLinker {
        val host = Host(this)
        return host.linker(bindings(host))
    }

    internal fun bindings(host: Host = Host(this)): WasiBindings {
        val bindings = WasiBindings(observer)
        if (preview2) {
            bindings.p2Types()
            host.preview2(bindings)
        }
        if (preview3) {
            bindings.p3Types()
            host.preview3(bindings)
        }
        return bindings
    }

    internal fun commandSignature(name: String): String? = when {
        preview2 && name in p2 -> "()->result(_,_)"
        preview3 && name in p3 -> "async ()->result(_,_)"
        else -> null
    }

    /** Ambiguous worlds require the exact declared export, including the patch. */
    public suspend fun run(
        component: Component,
        entry: String? = null,
        store: Store = Store(),
    ): Int {
        val commands = component.exports.filter { key ->
            val name = component.exportName(key)?.implements ?: key
            val signature = commandSignature(name) ?: return@filter false
            component.exportSignature(key, "run") == signature
        }
        val export = entry ?: commands.singleOrNull()
            ?: throw ComponentLinkException("expected one enabled wasi:cli/run export, found $commands")
        if (export !in commands) throw ComponentLinkException("unavailable wasi:cli/run export '$export'")
        return try {
            val instance = linker().instantiate(component, store)
            try {
                when ((instance.call(export, "run") as ComponentVariant).case) {
                    "ok" -> 0
                    "err" -> 1
                    else -> throw ComponentTrap("invalid command status")
                }
            } finally {
                instance.close()
            }
        } catch (exit: WasiProcessExit) {
            exit.exitCode.toInt()
        }
    }

    private companion object {
        val p2 = (0..12).map { "wasi:cli/run@0.2.$it" }.toSet()
        val p3 = (0..3).map { "wasi:cli/run@0.3.$it" }.toSet()
    }
}

internal class Host(val services: WasiComponents) {
    fun linker(bindings: WasiBindings, handler: String? = null): ComponentLinker {
        val linker = ComponentLinker().registerParticipant(WasiComponentState(this, handler))
        if (services.preview3) {
            linker.registerSink(stdout)
            linker.registerSink(stderr)
        }
        bindings.install(linker)
        return linker
    }

    val config = services.config
    var seed: List<Long>? = null
    val stdout = StandardSink(1, config.standardOutput, config.limits.maxTransferBytes)
    val stderr = StandardSink(2, config.standardError, config.limits.maxTransferBytes)
    val sockets = Sockets(this)
    var descriptors = 0
    val transferLimit = config.limits.maxTransferBytes

    fun now(id: Int): ULong = config.clock.timeNanos(id, 1u) ?: throw ComponentTrap("clock $id unavailable")
    fun resolution(id: Int): ULong = config.clock.resolutionNanos(id) ?: throw ComponentTrap("clock $id unavailable")

    fun environment(): List<List<String>> = config.environment.map { listOf(it.key, it.value) }

    fun terminal(which: WasiTerminal) = option(if (which in services.terminals) Terminal() else null)

    suspend fun bytes(size: Long, source: WasiRandom = config.random): ByteArray {
        if (size !in 0..transferLimit.toLong()) throw ComponentTrap("random request exceeds limit")
        return ByteArray(size.toInt()).also { source.fill(it) }
    }

    suspend fun word(source: WasiRandom = config.random): Long {
        val data = bytes(8, source)
        return data.indices.fold(0L) { word, i -> word or ((data[i].toLong() and 255) shl (8 * i)) }
    }

    suspend fun seed(): List<Long> = seed ?: listOf(word(services.insecureRandom), word(services.insecureRandom))
        .also { seed = it }
}

internal class Terminal : ComponentResource
internal fun option(value: Any?): ComponentVariant =
    if (value == null) ComponentVariant("none") else ComponentVariant("some", value)
internal fun ok(value: Any? = Unit) = ComponentVariant("ok", value)
internal fun err(value: Any? = Unit) = ComponentVariant("err", value)
internal fun exit(status: ComponentVariant): Nothing = throw WasiProcessExit(if (status.case == "ok") 0u else 1u)
internal fun time(nanos: ULong): ComponentRecord = ComponentRecord(
    "seconds" to (nanos / 1_000_000_000uL).toLong(),
    "nanoseconds" to (nanos % 1_000_000_000uL).toInt(),
)

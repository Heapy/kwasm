package io.heapy.kwasm.wasi

import io.heapy.kwasm.ExperimentalKwasmApi

internal const val STANDARD_DESCRIPTOR_COUNT = 3
internal const val MAX_WASI_DESCRIPTORS = 65_536

/** Local process policy. Restore applies the receiving host's limits. */
@ExperimentalKwasmApi
public data class WasiLimits(
    /** Live descriptors, including standard streams and preopens. */
    public val maxDescriptors: Int = MAX_WASI_DESCRIPTORS,
    public val maxPathBytes: Int = 4096,
    public val maxIovecs: Int = 1024,
    public val maxPollSubscriptions: Int = 1024,
    /** Total requested bytes across one vector operation, or one random_get. */
    public val maxTransferBytes: Int = 64 * 1024 * 1024,
) {
    init {
        require(maxDescriptors in STANDARD_DESCRIPTOR_COUNT..MAX_WASI_DESCRIPTORS) {
            "maxDescriptors must be in $STANDARD_DESCRIPTOR_COUNT..$MAX_WASI_DESCRIPTORS"
        }
        require(maxPathBytes >= 0) { "maxPathBytes must be non-negative" }
        require(maxIovecs >= 0) { "maxIovecs must be non-negative" }
        require(maxPollSubscriptions >= 0) { "maxPollSubscriptions must be non-negative" }
        require(maxTransferBytes >= 0) { "maxTransferBytes must be non-negative" }
    }
}

/** One explicit directory capability exposed to the guest. */
@ExperimentalKwasmApi
public data class WasiPreopen(
    public val guestPath: String,
    public val directory: WasiDirectory,
    public val rightsBase: ULong = WasiRights.DIRECTORY_DEFAULT,
    public val rightsInheriting: ULong =
        WasiRights.DIRECTORY_DEFAULT or WasiRights.REGULAR_FILE_DEFAULT,
) {
    init {
        require(guestPath.isNotEmpty()) { "preopen guestPath must not be empty" }
        require('\u0000' !in guestPath) { "preopen guestPath must not contain NUL" }
    }
}

/** Configuration and explicit capabilities for one WASI process instance. */
@ExperimentalKwasmApi
public data class WasiConfig(
    public val arguments: List<String> = emptyList(),
    public val environment: Map<String, String> = emptyMap(),
    public val preopens: List<WasiPreopen> = emptyList(),
    public val standardInput: WasiInput = ByteArrayWasiInput(ByteArray(0)),
    public val standardOutput: WasiOutput = BufferWasiOutput(),
    public val standardError: WasiOutput = BufferWasiOutput(),
    public val clock: WasiClock = SystemWasiClock(),
    public val random: WasiRandom = SystemWasiRandom,
    public val limits: WasiLimits = WasiLimits(),
    /** Transferred to this process at fd 3 + preopens.size and up, in order. */
    public val sockets: List<WasiSocketGrant> = emptyList(),
) {
    init {
        arguments.forEach { require('\u0000' !in it) { "arguments must not contain NUL" } }
        environment.forEach { (name, value) ->
            require(name.isNotEmpty()) { "environment names must not be empty" }
            require('=' !in name) { "environment names must not contain '='" }
            require('\u0000' !in name && '\u0000' !in value) {
                "environment entries must not contain NUL"
            }
        }
    }
}

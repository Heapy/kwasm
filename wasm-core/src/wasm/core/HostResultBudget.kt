package io.heapy.kwasm

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal class PendingUsage(val results: Int, val bytes: Long)

/**
 * Limits apply across all participating adapters on a store. Only the confined guest
 * and restore path can add results. Abandoned-call cleanup may concurrently release them.
 */
@InternalKwasmApi
@OptIn(ExperimentalAtomicApi::class)
public class HostResultBudget internal constructor(config: StoreConfig) {
    private val maxResults = config.maxPendingHostResults
    private val maxBytes = config.maxPendingHostBytes
    private val totals = AtomicReference(PendingUsage(0, 0))
    internal val usage: PendingUsage get() = totals.load()

    /** Preflight an addition without reserving it. Calls for the same store are serialized. */
    public fun check(
        results: Int,
        bytes: Long,
        exceeded: (limit: String, actual: Long, maximum: Long) -> Nothing,
    ) {
        // All results are ByteArrays. Even the maximum signed Int count fits this sum.
        require(results >= 0 && bytes in 0..results.toLong() * Int.MAX_VALUE)
        val current = usage
        if (results > maxResults - current.results) {
            exceeded("maxPendingHostResults", current.results.toLong() + results, maxResults.toLong())
        }
        if (bytes > maxBytes - current.bytes) {
            exceeded("maxPendingHostBytes", current.bytes + bytes, maxBytes)
        }
    }

    /** Publish an already checked addition or release. No limit failure is possible at restore commit. */
    public fun record(results: Int, bytes: Long) {
        if (results == 0 && bytes == 0L) return
        while (true) {
            val current = usage
            val next = PendingUsage(current.results + results, current.bytes + bytes)
            if (totals.compareAndSet(current, next)) return
        }
    }
}

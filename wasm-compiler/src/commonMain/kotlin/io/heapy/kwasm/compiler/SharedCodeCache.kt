@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompilationId
import io.heapy.kwasm.CompiledCode
import io.heapy.kwasm.CompiledFrame
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.InternalKwasmApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@InternalKwasmApi
public data class CodeKey(public val id: CompilationId, public val function: Int, public val body: Int)

/** [dispose] must not throw. It may release a class loader, generated pages or an external handle. */
@InternalKwasmApi
public class GeneratedCode(
    public val region: CompiledRegion,
    public val bytes: Int,
    public val dispose: () -> Unit = {},
) {
    init { require(bytes > 0) }
}

@InternalKwasmApi
public class CompilationBudget internal constructor(public val maxBytes: Int, private val deadline: TimeMark) {
    public val expired: Boolean get() = deadline.hasPassedNow()
}

/**
 * Shared FIFO of immutable code. A duplicate request during compilation returns to the VM
 * immediately. Backends check the deadline between compilation stages. A late result is
 * released even when an indivisible platform operation overshoots its deadline.
 */
@InternalKwasmApi
public class SharedCodeCache(
    private val maxBytes: Int,
    private val maxEntries: Int = 256,
    private val timeout: Duration = 100.milliseconds,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    init { require(maxEntries > 0 && maxBytes >= 0 && timeout.isPositive()) }

    private class State(
        val ready: Map<CodeKey, Entry> = emptyMap(),
        val building: Map<CodeKey, Any> = emptyMap(),
        val bytes: Int = 0,
    )
    private val state = AtomicReference(State())
    public val bytes: Int get() = state.load().bytes
    public val size: Int get() = state.load().ready.size

    public fun getOrCompile(key: CodeKey, build: (CompilationBudget) -> GeneratedCode?): CompiledRegion? {
        if (maxBytes == 0) return null
        val ticket = Any()
        while (true) {
            val current = state.load()
            current.ready[key]?.let { return it.region }
            if (key in current.building || current.building.size >= maxEntries) return null
            val next = State(current.ready, current.building + (key to ticket), current.bytes)
            if (state.compareAndSet(current, next)) break
        }
        var product: GeneratedCode? = null
        var published = false
        try {
            val budget = CompilationBudget(maxBytes, clock.markNow() + timeout)
            product = build(budget) ?: return null
            val layout = product.region.layout
            require(key.function == layout.function && key.body == layout.root) { "wrong compiled region" }
            if (product.bytes > maxBytes) return null
            val entry = Entry(product)
            while (true) {
                val current = state.load()
                if (current.building[key] !== ticket || budget.expired) return null
                val ready = current.ready.toMutableMap()
                var kept = current.bytes
                val victims = mutableListOf<Entry>()
                val oldest = ready.values.iterator()
                while (ready.size >= maxEntries || kept > maxBytes - product.bytes) {
                    val victim = oldest.next()
                    oldest.remove()
                    victims += victim
                    kept -= victim.bytes
                }
                ready[key] = entry
                val next = State(ready, current.building - key, kept + product.bytes)
                if (state.compareAndSet(current, next)) {
                    published = true
                    for (victim in victims) victim.retire()
                    return entry.region
                }
            }
        } finally {
            if (!published) {
                while (true) {
                    val current = state.load()
                    if (current.building[key] !== ticket) break
                    val next = State(current.ready, current.building - key, current.bytes)
                    if (state.compareAndSet(current, next)) break
                }
                product?.dispose?.invoke()
            }
        }
    }

    /** Invalidate pending builds as well as future calls through already bound handles. */
    public fun clear() {
        val old = state.exchange(State())
        for (entry in old.ready.values) entry.retire()
    }

    private class Entry(product: GeneratedCode) : CompiledCode {
        val bytes = product.bytes
        val region = CompiledRegion(product.region.layout, this)
        private val resource = AtomicReference<GeneratedCode?>(product)
        // The sign bit closes admission. The low bits count live executions.
        private val active = AtomicInt(0)
        override val retired: Boolean get() = active.load() < 0

        override fun run(frame: CompiledFrame, block: Int): Int {
            while (true) {
                val count = active.load()
                if (count < 0 || count == Int.MAX_VALUE) return CompiledCode.UNAVAILABLE
                if (active.compareAndSet(count, count + 1)) break
            }
            try {
                return checkNotNull(resource.load()).region.code.run(frame, block)
            } finally {
                if (active.addAndFetch(-1) == Int.MIN_VALUE) release()
            }
        }

        fun retire() {
            if (active.addAndFetch(Int.MIN_VALUE) == Int.MIN_VALUE) release()
        }

        private fun release() {
            checkNotNull(resource.exchange(null)).dispose()
        }
    }
}

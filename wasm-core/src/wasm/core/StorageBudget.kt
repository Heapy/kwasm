package io.heapy.kwasm

import io.heapy.kwasm.binary.Module

/** Each distinct memory or table contributes once, including storage supplied by the host. */
@ExperimentalKwasmApi
public data class StorageStats(
    public val memories: Int,
    public val memoryBytes: Long,
    public val tables: Int,
    public val tableElements: Long,
    /** Backing array slots including spare capacity for future grows. */
    public val tableCapacity: Long,
    /** Backing bytes including spare capacity. Uniform sparse ranges have no byte array. */
    public val memoryCapacityBytes: Long = memoryBytes,
    public val pendingHostResults: Int = 0,
    public val pendingHostBytes: Long = 0,
)

/** Space available for the incoming snapshot after replacing the target's unique bindings. */
@InternalKwasmApi
public class StorageAllowance internal constructor(
    public val memoryBytes: Long,
    public val tableElements: Long,
)

/** Only scalar counters and limits. Retaining a memory must not retain its store or siblings. */
internal class StorageBudget(limits: ExecutionLimits, val heapGuard: HeapGuard?) {
    private val byteLimit = limits.maxMemoryBytes
    private val elementLimit = limits.maxTableElements
    private var memories = 0
    private var bytes = 0L
    private var memoryCapacity = 0L
    private var tables = 0
    private var elements = 0L
    private var capacity = 0L
    var restoring = false
        private set
    var revision = 0L
        private set

    fun stats(pending: PendingUsage?): StorageStats = StorageStats(
        memories, bytes, tables, elements, capacity, memoryCapacity,
        pending?.results ?: 0, pending?.bytes ?: 0L,
    )

    /** Check every declaration before allocating the first local backing array. */
    fun preflight(module: Module, imports: ResolvedImports) {
        if (restoring) throw InstantiationFailure("cannot instantiate during storage restoration")
        var remainingBytes = byteLimit - bytes
        var remainingElements = elementLimit - elements
        for (memory in imports.memories.distinctBindings(imports.aliases.memories)) {
            if (memory.budget === this) continue
            if (memory.budget != null) throw LinkException("imported memory belongs to another store")
            remainingBytes = charge(remainingBytes, memory.byteSize.toULong(), "memory byte", byteLimit)
        }
        for (table in imports.tables.distinctBindings(imports.aliases.tables)) {
            if (table.budget === this) continue
            if (table.budget != null) throw LinkException("imported table belongs to another store")
            remainingElements = charge(remainingElements, table.size.toULong(), "table element", elementLimit)
        }
        for (memory in module.memories) {
            val size = memory.type.pageSize
            val count = memory.type.limits.min
            if (count > remainingBytes.toULong() / size) {
                throw InstantiationFailure("store memory byte limit $byteLimit exceeded, need $count pages of $size bytes with $remainingBytes remaining")
            }
            remainingBytes -= (count * size).toLong()
        }
        for (table in module.tables) {
            remainingElements = charge(remainingElements, table.type.limits.min, "table element", elementLimit)
        }
    }

    private fun charge(remaining: Long, amount: ULong, kind: String, limit: Long): Long {
        if (amount > remaining.toULong()) {
            throw InstantiationFailure("store $kind limit $limit exceeded, need $amount with $remaining remaining")
        }
        return remaining - amount.toLong()
    }

    /** No claim is published until initialization, including allocation listeners, has succeeded. */
    fun attach(instance: Instance) {
        if (instance.memories.isEmpty() && instance.tables.isEmpty()) return
        preflight(instance.module, instance.imports)
        for (memory in instance.memories) {
            if (memory.budget === this) continue
            memory.budget = this
            memories++
            bytes += memory.byteSize
            memoryCapacity += memory.capacityBytes
        }
        for (table in instance.tables) {
            if (table.budget === this) continue
            table.budget = this
            tables++
            elements += table.size
            capacity += table.capacity
        }
        revision++
    }

    /** A failed fresh restore owns only private storage and has never been published. */
    fun discardFresh(instance: Instance) {
        check(instance.imports.memories.isEmpty() && instance.imports.tables.isEmpty())
        for (memory in instance.memories) {
            memory.budget = null
            memories--
            bytes -= memory.byteSize
            memoryCapacity -= memory.capacityBytes
        }
        for (table in instance.tables) {
            table.budget = null
            tables--
            elements -= table.size
            capacity -= table.capacity
        }
        revision++
    }

    fun availableMemoryBytes(): Long = if (restoring) 0 else byteLimit - bytes
    fun availableTableElements(): Long = if (restoring) 0 else elementLimit - elements

    fun resizeMemory(delta: Long, capacityDelta: Long) {
        bytes += delta
        memoryCapacity += capacityDelta
        revision++
    }

    fun resizeTable(delta: Int, capacityDelta: Int) {
        elements += delta
        capacity += capacityDelta
        revision++
    }

    fun available(replacing: Instance?): StorageAllowance {
        var availableBytes = byteLimit - bytes
        var availableElements = elementLimit - elements
        if (replacing != null) {
            for (memory in replacing.snapshotMemories) availableBytes += memory.byteSize
            for (table in replacing.snapshotTables) availableElements += table.size
        }
        return StorageAllowance(availableBytes, availableElements)
    }

    fun validateRestore(target: Instance, snapshot: RuntimeInstanceSnapshot) {
        val available = available(target)
        var remaining = available.memoryBytes
        for (memory in snapshot.memories) {
            if (memory.byteSize > remaining) {
                throw SnapshotStateException("restored storage exceeds the store's remaining memory or table budget")
            }
            remaining -= memory.byteSize
        }
        if (snapshot.tables.sumOf { it.size.toLong() } > available.tableElements) {
            throw SnapshotStateException("restored storage exceeds the store's remaining memory or table budget")
        }
    }

    /** A host participant cannot consume the checked headroom between validation and installation. */
    fun <T> duringRestore(block: () -> T): T {
        if (restoring) throw SnapshotStateException("storage restoration is already in progress")
        restoring = true
        return try {
            block()
        } finally {
            restoring = false
        }
    }
}

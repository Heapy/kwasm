package io.heapy.kwasm.snapshot

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.sha256

private const val MAGIC = 0x44524854 // THRD
private const val VERSION = 2
private const val DIGEST = 32

/** Number objects in binding order so two identical modules cannot silently change their sharing graph. */
private fun fingerprint(members: List<Instance>, limits: SnapshotLimits): ByteArray {
    val writer = CheckpointWriter(limits.maxSnapshotBytes)
    val ids = mutableMapOf<Any, Int>()
    fun identity(value: Any) = writer.int(ids.getOrPut(value) { ids.size })
    with(writer) {
        int(members.size)
        for (member in members) {
            blob(member.module.encodedSha256())
            int(member.memories.size)
            for (memory in member.memories) {
                identity(memory)
                int(memory.indexType.ordinal)
                int(memory.pageSize)
                flag(memory.shared)
                flag(memory.maxPages != null)
                long(memory.maxPages?.toLong() ?: 0L)
            }
            int(member.tables.size)
            for (table in member.tables) {
                identity(table)
                int(table.max ?: -1)
            }
            int(member.globals.size)
            member.globals.forEach(::identity)
            int(member.tags.size)
            member.tags.forEach(::identity)
            int(member.imports.functions.size)
            for (binding in member.imports.functions) when (binding) {
                is GuestFunctionAddress -> {
                    int(members.indexOf(binding.instance).also {
                        if (it < 0) throw SnapshotStateException("unknown thread import owner")
                    })
                    int(binding.functionIndex)
                }
                is HostImport -> {
                    int(-1)
                    identity(binding)
                }
            }
        }
    }
    return sha256(writer.bytes())
}

/** Snapshot a whole cooperative Store. No guest stack, queue or shared memory can be transferred alone. */
@ExperimentalKwasmApi
public object ThreadSnapshot {
    public suspend fun capture(group: GuestThreads, limits: SnapshotLimits = SnapshotLimits()): ByteArray =
        group.store.withThreadCapture(group) { state ->
            val codec = ComponentCodec(state.members, group.store, limits)
            val out = CheckpointWriter(limits.maxSnapshotBytes - DIGEST)
            with(out) {
                int(MAGIC)
                int(VERSION)
                blob(fingerprint(state.members, limits))
                int(group.quantum)
                int(group.maxThreads)
                int(state.nextId)
                long(state.fuel)
                int(state.countdown)
                for (i in state.members.indices) {
                    codec.checkStorage(i, state.storage[i])
                    blob(codec.encode(i, state.member(i)))
                }
                int(state.threads.size)
                for (task in state.threads) {
                    int(task.id)
                    int(task.owner)
                    int(task.entry)
                    int(task.phase.ordinal)
                    int(task.budget)
                    if (task.phase == ThreadPhase.Waiting) {
                        int(task.memory)
                        long(task.address)
                        long(task.remainingNanos)
                    }
                    int(task.segments.size)
                    for (part in task.segments) {
                        int(part.owner)
                        blob(codec.encode(part.owner, part.state))
                    }
                }
            }
            val payload = out.bytes()
            payload + sha256(payload)
        }

    /**
     * Supply modules in their original instantiation order and fresh host bindings.
     * Each call to [link] sees only earlier members. No start function or initializer runs.
     */
    public fun restore(
        bytes: ByteArray,
        modules: List<Module>,
        config: StoreConfig = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = Long.MAX_VALUE),
        clock: GuestThreadClock = GuestThreadClock.monotonic(),
        limits: SnapshotLimits = SnapshotLimits(),
        maxThreads: Int = 4096,
        link: (index: Int, members: List<Instance>) -> ResolvedImports = { _, _ -> ResolvedImports() },
    ): GuestThreads {
        require(maxThreads > 0)
        if (bytes.size.toLong() > limits.maxSnapshotBytes || bytes.size < DIGEST + 8 || modules.isEmpty()) {
            throw SnapshotFormatException("invalid thread snapshot size or empty module graph")
        }
        val payload = bytes.copyOf(bytes.size - DIGEST)
        if (!sha256(payload).contentEquals(bytes.copyOfRange(payload.size, bytes.size))) {
            throw SnapshotFormatException("thread snapshot checksum mismatch")
        }
        val input = CheckpointReader(payload)
        input.expect(MAGIC)
        input.expect(VERSION)
        val topology = input.blob(DIGEST)
        val quantum = input.int()
        val capacity = input.int()
        if (quantum <= 0 || capacity !in 1..maxThreads) throw SnapshotFormatException("invalid thread policy")
        val nextId = input.int()
        val fuel = input.long()
        val interval = input.int()
        val store = Store(config)
        try {
            val group = GuestThreads(store, quantum, capacity, clock)
            KwasmSnapshot.requireSnapshotConfiguration(store)
            val members = ArrayList<Instance>()
            for ((index, module) in modules.withIndex()) {
                members += Instance.forSnapshot(store, module, link(index, members.toList()))
            }
            if (!topology.contentEquals(fingerprint(members, limits))) {
                throw SnapshotStateException("different module graph or thread import bindings")
            }
            val codec = ComponentCodec(members, store, limits)
            val storage = members.indices.map { codec.decode(it, input.blob()) }
            val tasks = List(input.count(capacity, minimumWidth = 24)) {
                val id = input.int()
                val owner = input.index(members.size)
                val entry = input.int()
                val phase = ThreadPhase.entries[input.index(ThreadPhase.entries.size)]
                val budget = input.int()
                val waiting = phase == ThreadPhase.Waiting
                val memory = if (waiting) input.int() else -1
                val address = if (waiting) input.long() else 0L
                val timeout = if (waiting) input.long() else -1L
                val segments = List(input.count(maxOf(1, limits.maxFrames), minimumWidth = 8)) {
                    val member = input.index(members.size)
                    ThreadSegment(member, codec.decode(member, input.blob()))
                }
                ThreadState(id, owner, entry, phase, budget, segments, memory, address, timeout)
            }
            input.end()
            group.restoreState(storage, tasks, nextId, fuel, interval, codec.owners)
            return group
        } catch (failure: Throwable) {
            store.cancel()
            throw failure
        }
    }
}

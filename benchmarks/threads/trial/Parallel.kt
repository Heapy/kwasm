package io.heapy.kwasm.benchmarks.threads

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Independent Stores share a fixed segment only. The parent must join before work is released. */
internal suspend fun Trial.parallel(module: Module): Result = coroutineScope {
    val parentStore = store()
    val workers = mutableListOf<Pair<Instance, List<Value>>>()
    try {
        val segment = SharedSegment()
        fun memory() = MemoryInstance(memoryType, segment)
        val spawn = HostImport(spawnType) { args ->
            val tid = Value.I32(workers.size + 1)
            check(tid.v <= count)
            val nested = HostImport(spawnType) { _: List<Value> -> error("unexpected nested spawn") }
            val child = Instance(store(worker = true), module, ResolvedImports(functions = listOf(nested), memories = listOf(memory())))
            workers += child to listOf(tid, args.single())
            listOf(tid)
        }
        val parent = Instance(parentStore, module, ResolvedImports(functions = listOf(spawn), memories = listOf(memory())))
        parent.runStart()
        val root = async { parent.invoke("run", arguments()) }
        // Keep the same deterministic launch policy as the cooperative driver.
        parentStore.status.first { it == StoreStatus.WaitingForAtomic }
        check(workers.size == count)
        val jobs = workers.map { (instance, args) ->
            async(Dispatchers.Default) {
                instance.runStart()
                check(instance.invoke(ENTRY, args).isEmpty())
                instance.store.result()
            }
        }
        val delay = if (pause) {
            stop(workers.map { it.first.store }) {
                // Now no worker can notify. A woken root invalidates this sample.
                check(parentStore.status.value == StoreStatus.WaitingForAtomic)
            }
        } else 0L
        val results = jobs.awaitAll()
        checkResult(root.await(), results.size)
        val host = parentStore.result()
        Result(host.work + results.sumOf { it.work }, delay, host.register + results.sumOf { it.register },
            host.exits + results.sumOf { it.exits })
    } finally {
        workers.forEach { it.first.store.cancel() }
        parentStore.cancel()
    }
}

package io.heapy.kwasm.plugin.host

import io.heapy.kwasm.ExternalValue
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Linker
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.benchmarks.study.plugin.PluginBatch
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wasi.WASI_SNAPSHOT_PREVIEW1
import io.heapy.kwasm.wasi.WasiPreview1
import kotlinx.coroutines.runBlocking
import java.util.function.Function

public class Analysis(bytes: ByteArray) : Function<ByteArray, ByteArray> {
    private val module = Module.decode(bytes)

    override fun apply(graph: ByteArray): ByteArray = runBlocking {
        val batch = PluginBatch(graph)
        val mode = System.getenv("KWASM_PLUGIN_PROFILE")
        val profile = mode != null
        val store = if (profile) Store(StoreConfig(
            fuelEnabled = true, initialFuel = Long.MAX_VALUE,
            instructionCosts = if (mode == "source") InstructionCostTable { 1L } else null,
        )) else Store()
        val host = WasiPreview1()
        try {
            when (val policy = System.getenv("KWASM_PLUGIN_POLICY")) {
                null -> Unit
                "indexed" -> store.enableIndexedAccess()
                "access" -> store.enableIndexedAccess(stores = true)
                else -> error("Unknown plugin policy $policy")
            }
            val linker = Linker()
            for (import in module.imports.distinctBy { it.module to it.field }) {
                if (import.module == WASI_SNAPSHOT_PREVIEW1) {
                    linker.define(import.module, import.field, ExternalValue.Function(host.hostImport(import.field)))
                }
            }
            batch.define(linker)
            val guest = linker.instantiate(module, store)
            host.attach(guest)
            guest.runStart()
            if (profile) store.enableRegionProfiling(module, maxSites = 65_536, maxTargets = 32)
            val before = if (profile) store.fuel else 0L
            val result = batch.run(guest)
            if (profile) {
                val work = checkNotNull(store.regionProfile())
                val paid = before - store.fuel
                val assigned = work.regions.sumOf { it.paid }
                check(work.overflowEvents == 0L && work.overflowPaid == 0L)
                check(assigned <= paid && (mode != "source" || assigned == paid)) {
                    "Unexpected work distribution in $mode ($assigned of $paid)"
                }
                val distribution = work.regions.groupBy { it.tier }.entries.joinToString(" ") { (tier, rows) ->
                    "$tier=${rows.sumOf { it.paid }} ${tier}Entries=${rows.sumOf { it.entries }}"
                }
                println("KWASM_PROFILE source=$paid remainder=${paid - assigned} $distribution")
            }
            result
        } finally {
            store.cancel()
            host.close()
        }
    }
}

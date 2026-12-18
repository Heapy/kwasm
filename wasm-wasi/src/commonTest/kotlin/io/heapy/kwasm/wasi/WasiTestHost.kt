package io.heapy.kwasm.wasi

import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.Value

/** Exercise ABI layouts directly, without linking a guest. */
internal class WasiTestHost(private val memory: MemoryInstance, val config: WasiConfig = WasiConfig()) {
    private val process = WasiProcess(config)

    suspend fun call(name: String, arguments: List<Value>): List<Value> =
        WasiProcess.operations.getValue(name).call(process, memory, arguments)
}

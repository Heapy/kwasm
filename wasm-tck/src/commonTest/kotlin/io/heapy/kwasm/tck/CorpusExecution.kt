package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.InstructionCostTable
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig

// Recursing exhaustion tests must hit a guest limit before exhausting the host.
// A custom cost table forces one source instruction at a time, even in hot loops.
internal fun corpusStore(stepped: Boolean): Store = Store(StoreConfig(
    limits = ExecutionLimits(maxFrames = 4096),
    fuelEnabled = stepped,
    initialFuel = if (stepped) Long.MAX_VALUE else 0L,
    instructionCosts = if (stepped) InstructionCostTable { 1L } else null,
))

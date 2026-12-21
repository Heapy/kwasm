package io.heapy.kwasm.benchmarks.wasi

internal fun componentWorkload(kind: String, wasm: ByteArray): Workload =
    error("component $kind (${wasm.size} bytes) is unavailable on the Preview 1 baseline")

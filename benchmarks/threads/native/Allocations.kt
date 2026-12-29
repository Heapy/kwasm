package io.heapy.kwasm.benchmarks.threads

import io.heapy.kwasm.benchmarks.study.sampleAllocations

internal actual suspend fun allocations(body: suspend () -> Unit): Long? = sampleAllocations(body)

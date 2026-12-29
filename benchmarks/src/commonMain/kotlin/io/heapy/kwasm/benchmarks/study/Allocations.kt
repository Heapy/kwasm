package io.heapy.kwasm.benchmarks.study

/** JVM caller-thread bytes or Native heap objects. A second Native sweep makes the sample indeterminate. */
public expect suspend fun sampleAllocations(body: suspend () -> Unit): Long?

public suspend fun managedAllocations(body: suspend () -> Unit): Long =
    checkNotNull(sampleAllocations(body)) { "collection during allocation probe" }

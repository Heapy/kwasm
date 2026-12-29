@file:OptIn(kotlin.native.runtime.NativeRuntimeApi::class, ExperimentalStdlibApi::class)

package io.heapy.kwasm.benchmarks.study

import kotlin.native.runtime.GC

// Adjacent sweeps count objects exactly, even when the allocator reuses its existing pages.
public actual suspend fun sampleAllocations(body: suspend () -> Unit): Long? {
    // Large decodes can exceed the adaptive floor between the two explicit collections.
    val previous = GC.minHeapBytes
    try {
        GC.minHeapBytes = maxOf(previous, 64L * 1024 * 1024)
        return adjacentSweeps(body)
    } finally {
        GC.minHeapBytes = previous
    }
}

private suspend fun adjacentSweeps(body: suspend () -> Unit): Long? {
    GC.collect()
    val before = checkNotNull(GC.lastGCInfo)
    body()
    GC.collect()
    val after = checkNotNull(GC.lastGCInfo)
    if (after.epoch != before.epoch + 1) return null
    val heap = after.sweepStatistics.getValue("heap")
    return heap.sweptCount + heap.keptCount - before.sweepStatistics.getValue("heap").keptCount
}

package io.heapy.kwasm.benchmarks.threads

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory

// Sample all live threads. Discard a trial if a pool thread disappeared.
internal actual suspend fun allocations(body: suspend () -> Unit): Long? {
    val bean = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
    check(bean.isThreadAllocatedMemorySupported)
    if (!bean.isThreadAllocatedMemoryEnabled) bean.isThreadAllocatedMemoryEnabled = true
    val ids = bean.allThreadIds
    val before = bean.getThreadAllocatedBytes(ids)
    body()
    val after = bean.getThreadAllocatedBytes(ids)
    if (ids.toSet() != bean.allThreadIds.toSet() || before.any { it < 0 } || after.any { it < 0 }) return null
    return after.sum() - before.sum()
}

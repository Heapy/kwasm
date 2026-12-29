package io.heapy.kwasm.benchmarks.study

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory

public actual suspend fun sampleAllocations(body: suspend () -> Unit): Long? {
    val bean = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
    check(bean.isThreadAllocatedMemorySupported)
    if (!bean.isThreadAllocatedMemoryEnabled) bean.isThreadAllocatedMemoryEnabled = true
    val thread = Thread.currentThread()
    val before = bean.getThreadAllocatedBytes(thread.id)
    body()
    check(Thread.currentThread() === thread)
    return bean.getThreadAllocatedBytes(thread.id) - before
}

package io.heapy.kwasm.benchmarks

import com.sun.management.ThreadMXBean
import io.heapy.kwasm.Instance
import io.heapy.kwasm.Value
import io.heapy.kwasm.asI32
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import kotlinx.coroutines.runBlocking

/** Diagnostic only. Neither HotSpot allocation counters nor the timing of GC are portable. */
public fun main() {
    println("${System.getProperty("java.vm.name")} ${Runtime.version()}")
    val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
    if (bean != null && bean.isThreadAllocatedMemorySupported) {
        bean.isThreadAllocatedMemoryEnabled = true
        val bench = WasmGcBenchmark()
        bench.prepare()
        try {
            println("Caller-thread bytes per operation, including the host call")
            bean.measure("arrayNewI32", bench::arrayNewI32)
            bean.measure("arrayNewI8", bench::arrayNewI8)
            bean.measure("arrayReadI32", bench::arrayReadI32)
            bean.measure("arrayWriteI32", bench::arrayWriteI32)
            bean.measure("arrayCopyI32", bench::arrayCopyI32)
            bean.measure("structNewMixed", bench::structNewMixed)
            bean.measure("snapshotCapture", bench::snapshotCapture)
            bean.measure("snapshotRestore", bench::snapshotRestore)
            bean.measure("snapshotRoundTrip", bench::snapshotRoundTrip)
        } finally {
            bench.cleanup()
        }
    } else {
        println("JVM thread allocation counters unavailable")
    }

    val bytes = WatComposer.compose("""
        (module
          (type (array i32))
          (memory 256)
          (func (export "produce") (result (ref 0))
            (array.new 0 (i32.const 77) (i32.const 4)))
          (func (export "use") (param (ref 0)) (result i32)
            (array.get 0 (local.get 0) (i32.const 2))))
    """.trimIndent())
    val (export, source) = exportArray(bytes)
    for (attempt in 1..10) {
        System.gc()
        if (source.values.all { it.refersTo(null) }) break
        Thread.sleep(25)
    }
    // Keep the export strongly reachable until after inspecting the source references.
    println("Source references cleared while holding the array ${source.mapValues { it.value.refersTo(null) }}")
    val target = Instance(Module.decode(bytes))
    try {
        check(runBlocking { target.invoke("use", listOf(export)).single().asI32() } == 77)
        println("Independently decoded target read 77")
    } finally {
        target.store.cancel()
    }
}

private inline fun ThreadMXBean.measure(name: String, work: () -> Int) {
    val expected = work()
    // Let HotSpot finish optimizing the struct allocation loop before sampling.
    repeat(512) { check(work() == expected) }
    val samples = LongArray(9) {
        val start = currentThreadAllocatedBytes
        repeat(8) { check(work() == expected) }
        (currentThreadAllocatedBytes - start) / 8
    }
    samples.sort()
    println("$name ${samples[samples.size / 2]}")
}

private fun exportArray(bytes: ByteArray): Pair<Value, Map<String, WeakReference<*>>> = runBlocking {
    val source = Instance(Module.decode(bytes))
    try {
        source.invoke("produce").single() to mapOf(
            "instance" to WeakReference(source),
            "store" to WeakReference(source.store),
            "module" to WeakReference(source.module),
            "memory" to WeakReference(source.memories.single().borrowBytes()),
        )
    } finally {
        source.store.cancel()
    }
}

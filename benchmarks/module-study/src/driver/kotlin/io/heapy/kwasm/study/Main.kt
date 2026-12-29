package io.heapy.kwasm.study

import io.heapy.kwasm.benchmarks.study.managedAllocations
import io.heapy.kwasm.benchmarks.study.runRegisterStudy
import io.heapy.kwasm.vector.installPlatformVectorLoops

public fun main(args: Array<String>) {
    val policy = args.first()
    val workload = args.drop(1).toTypedArray()
    val name = when (val guest = workload.first()) {
        "layout", "scroll", "compile" -> "guest"
        "fuel" -> "coremark"
        "c-mixer" -> "mixer"
        else -> guest
    }
    val allocations = if (workload.getOrNull(4) == "alloc") ::managedAllocations else null
    when (policy) {
        "vm" -> runRegisterStudy(workload, allocations)
        "kernels" -> runRegisterStudy(workload, allocations) { _, store -> store.installPlatformVectorLoops() }
        else -> try {
            runRegisterStudy(workload, allocations) { module, store ->
                check(install(policy, name, module, store)) { "missing or mismatched artifact for $name/$policy" }
            }
        } finally {
            finishPlatform(report = workload.getOrNull(4) == "breakdown" || allocations != null)
        }
    }
}

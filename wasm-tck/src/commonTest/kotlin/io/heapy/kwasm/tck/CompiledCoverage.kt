package io.heapy.kwasm.tck

import io.heapy.kwasm.CompiledCode
import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module

/** Count committed entries, including start functions and calls made before a command traps. */
internal class CompiledCoverage(private val backend: String) {
    private var functions = 0
    private var entries = 0L
    private var managed = 0L

    fun install(module: Module, store: Store, artifact: CompiledModule) {
        val counted = artifact.regions.map { region ->
            CompiledRegion(region.layout) { frame, block ->
                val exit = region.code.run(frame, block)
                if (exit != CompiledCode.UNAVAILABLE) {
                    entries++
                    if (region.layout.managed != null) managed++
                }
                exit
            }
        }
        check(store.installCompiledModule(module, CompiledModule(artifact.id, counted), artifact.id.spec))
        functions += counted.size
    }

    fun report(requireEntries: Boolean = false) {
        if (requireEntries) check(entries > 0) { "$backend did not enter compiled code" }
        println("kwasm $backend installed $functions functions with $entries entries")
        if (managed != 0L) println("kwasm $backend managed $managed entries")
    }
}

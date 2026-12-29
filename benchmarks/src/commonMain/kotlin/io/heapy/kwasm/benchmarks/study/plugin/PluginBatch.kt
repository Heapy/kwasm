package io.heapy.kwasm.benchmarks.study.plugin

import io.heapy.kwasm.Instance
import io.heapy.kwasm.Linker
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType

/** One request and one reply per IR module. Pointers stay inside the corresponding import. */
public class PluginBatch(private val graph: ByteArray) {
    private var reading = false
    private var reply: ByteArray? = null

    public fun define(linker: Linker) {
        val copy = FuncType(listOf(ValType.I32, ValType.I32), emptyList())
        linker.defineCallerAwareFunction("compiler", "graph", copy) { context, args ->
            check(!reading && reply == null && (args[1] as Value.I32).v == graph.size)
            val address = (args[0] as Value.I32).v.toUInt().toLong()
            context.caller.memories.single().store(address, graph)
            reading = true
            emptyList()
        }
        linker.defineCallerAwareFunction("compiler", "components", copy) { context, args ->
            val length = (args[1] as Value.I32).v
            check(reading && reply == null && length in 4..graph.size && length % 4 == 0)
            val address = (args[0] as Value.I32).v.toUInt().toLong()
            reply = context.caller.memories.single().load(address, length)
            reading = false
            emptyList()
        }
    }

    public suspend fun run(instance: Instance): ByteArray {
        check(!reading && reply == null)
        check(instance.invoke("analyze", listOf(Value.I32(graph.size))).isEmpty())
        return checkNotNull(reply).also { reply = null }
    }
}

@file:OptIn(kotlin.wasm.ExperimentalWasmInterop::class, kotlin.wasm.unsafe.UnsafeWasmMemoryApi::class)

import kotlin.wasm.WasmExport
import kotlin.wasm.WasmImport
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.withScopedMemoryAllocator

fun main() = Unit

@WasmImport("compiler", "graph")
private external fun graph(address: Int, bytes: Int)

@WasmImport("compiler", "components")
private external fun components(address: Int, bytes: Int)

private class Vertex(val id: Int, var edge: Int, val end: Int) {
    var discovery = -1
    var low = -1
    var active = false
    var self = false
}

/** Iterative Tarjan traversal. Deep call chains never grow the Wasm stack. */
private fun analyze(graph: IntArray): IntArray {
    val n = graph[0]
    require(n in 1..graph.size - 2 && graph[1] == n + 2 && graph[n + 1] == graph.size)
    val nodes = Array(n) { i ->
        val start = graph[i + 1]
        val end = graph[i + 2]
        require(start in n + 2..end && end <= graph.size)
        Vertex(i, start, end)
    }
    val labels = IntArray(n) { -1 }
    val path = ArrayList<Vertex>()
    val active = ArrayList<Vertex>()
    var time = 0

    fun push(node: Vertex) {
        node.low = time
        node.discovery = time++
        node.active = true
        active.add(node)
        path.add(node)
    }
    for (root in nodes) {
        if (root.discovery >= 0) continue
        push(root)
        while (path.isNotEmpty()) {
            val current = path.last()
            if (current.edge < current.end) {
                val callee = nodes[graph[current.edge++]]
                if (callee === current) current.self = true
                if (callee.discovery == -1) push(callee)
                else if (callee.active) current.low = minOf(current.low, callee.discovery)
                continue
            }
            path.removeAt(path.lastIndex)
            if (path.isNotEmpty()) {
                val parent = path.last()
                parent.low = minOf(parent.low, current.low)
            }
            if (current.low != current.discovery) continue
            var start = active.lastIndex
            var label = current.id
            while (active[start] !== current) label = minOf(label, active[start--].id)
            val recursive = current.self || start != active.lastIndex
            while (active.size > start) {
                val member = active.removeAt(active.lastIndex)
                member.active = false
                if (recursive) labels[member.id] = label
            }
        }
    }
    return labels
}

@WasmExport("analyze")
private fun analyzeBatch(bytes: Int) {
    require(bytes >= 12 && bytes % 4 == 0)
    withScopedMemoryAllocator { memory ->
        val base = memory.allocate(bytes).address
        graph(base.toInt(), bytes)
        val labels = analyze(IntArray(bytes / 4) { Pointer(base + it.toUInt() * 4u).loadInt() })
        for (i in labels.indices) Pointer(base + i.toUInt() * 4u).storeInt(labels[i])
        components(base.toInt(), labels.size * 4)
    }
}

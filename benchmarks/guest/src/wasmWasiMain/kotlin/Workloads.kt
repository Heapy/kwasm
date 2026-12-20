@file:OptIn(kotlin.wasm.ExperimentalWasmInterop::class)

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import io.heapy.kwasm.wat.WatComposer
import kotlin.wasm.WasmExport
import kotlin.wasm.WasmImport

fun main() = Unit

/** Compile a complete WAT module, including a loop and an explicit branch out of a block. */
@WasmExport("compile")
private fun compile(seed: Int): Int {
    val source = """
        (module
          (func (export "mix") (param i32 i32) (result i32)
            (block
              (loop
                local.get 0 i32.eqz br_if 1
                local.get 1 local.get 0 i32.xor i32.const 5 i32.rotl
                i32.const $seed i32.add local.set 1
                local.get 0 i32.const 1 i32.sub local.set 0
                br 0))
            local.get 1))
    """.trimIndent()
    val module = Module.decode(WatComposer.compose(source))
    val function = module.functions.single()
    val plan = checkNotNull(module.planRegisterBody(0, function.body, ControlKind.Function, null, true))
    plan.verifyStackMaps(module, 0)
    return plan.code.fold(plan.frameCost) { hash, word -> 31 * hash + word }
}

@WasmImport("ui", "place")
private external fun place(id: Int, x: Int, y: Int, width: Int, height: Int)

/** Interpolate in logical units and snap the edge to a 1.25× device pixel grid. */
private fun edge(index: Int, pitch: Int, inset: Int, start: Int, end: Int, fraction: Int): Int {
    val origin = index * pitch + inset
    val previous = origin - start
    val next = origin - end
    return ((previous * (256 - fraction) + next * fraction) * 5 + 512) shr 10
}

/** Virtualized grid. Only visible rectangles cross the host boundary. */
@WasmExport("layout")
private fun layout(viewport: Int, scroll: Int, fraction: Int): Int {
    val columns = maxOf(1, (viewport - 12) / 160)
    val width = (viewport - 12) / columns
    val first = scroll / 48
    var count = 0
    for (row in first..(scroll + 767) / 48) {
        for (column in 0 until columns) {
            val id = row * columns + column
            if (fraction == 0) {
                place(id, 8 + column * width, row * 48 - scroll, width - 4, 44)
            } else {
                val left = edge(column, width, 8, 0, 0, fraction)
                val right = edge(column + 1, width, 4, 0, 0, fraction)
                val top = edge(row, 48, 0, scroll - 16, scroll, fraction)
                val bottom = edge(row, 48, 44, scroll - 16, scroll, fraction)
                place(id, left, top, right - left, bottom - top)
            }
            count++
        }
    }
    return count
}

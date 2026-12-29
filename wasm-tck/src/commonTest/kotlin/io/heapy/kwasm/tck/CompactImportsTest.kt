package io.heapy.kwasm.tck

import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.LimitExceeded
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.binary.WasmDecodeException
import io.heapy.kwasm.wat.WatComposer
import io.heapy.kwasm.wat.WatException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class CompactImportsTest {
    private val features = ModuleFeatures(compactImports = true)
    private val text = """
        (module
          (import "" "" (func (result i32)))
          (import "α" (item "a" (func (result i32))) (item "b" (func (result i32))))
          (import "α" (item "") (item "c") (func (result i32)))
          (func (export "value") (result i32)
            call 0 call 1 i32.sub call 2 i32.add call 3 i32.sub call 4 i32.add))
    """.trimIndent()
    // wasm-tools 1.264.0 parse
    private val binary = (
        "0061736d010000000105016000017f021e030000000002ceb1007f020161" +
        "00000162000002ceb1007e000002000163030201000709010576616c7565" +
        "00050a12011000100010016b10026a10036b10046a0b"
    ).hexToByteArray()

    @Test
    fun bothEncodingsPreserveAllBindingsAndSourceCosts(): Unit = runBlocking {
        assertContentEquals(binary, WatComposer.compose(text))
        val denied = assertFailsWith<UnsupportedFeature> { Module.decode(binary) }
        assertEquals("compact-import-section", denied.feature)
        val compact = Module.decode(binary, features = features)
        assertFailsWith<UnsupportedFeature> { ModuleValidator.validate(compact) }
        ModuleValidator.validate(compact, features = features)
        val ordinary = Module.decode(WatComposer.compose("""
            (module
              (func (import "" "") (result i32))
              (import "α" "a" (func (result i32)))
              (import "α" "b" (func (result i32)))
              (import "α" "" (func (result i32)))
              (import "α" "c" (func (result i32)))
              (func (export "value") (result i32)
                call 0 call 1 i32.sub call 2 i32.add call 3 i32.sub call 4 i32.add))
        """))
        assertEquals(ordinary.imports, compact.imports)
        val bindings = ResolvedImports(List(5) { HostImport.constantI32(1 shl it) })
        for (mode in CorpusMode.entries) {
            suspend fun run(module: Module): Long {
                val store = mode.store()
                try {
                    val guest = Instance(store, module, bindings)
                    val fuel = store.fuel
                    assertEquals(listOf(Value.I32(11)), guest.invoke("value", emptyList()))
                    return fuel - store.fuel
                } finally {
                    store.cancel()
                }
            }
            assertEquals(run(ordinary), run(compact))
        }
    }

    @Test
    fun ceilingsCountExpandedImportsIncludingOrdinaryGroups() {
        val globals = WatComposer.compose("""
            (module (import "m" "a" (global i32))
                    (import "m" (item "b" (global i32)))
                    (import "m" (item "c") (item "d") (global i32)))
        """)
        fun check(bytes: ByteArray, limits: ModuleValidationLimits, name: String, count: Long) {
            val module = Module.decode(bytes, features = features)
            val read = assertFailsWith<LimitExceeded> { Module.decode(bytes, limits, features) }
            val validate = assertFailsWith<LimitExceeded> { ModuleValidator.validate(module, limits, features) }
            for (error in listOf(read, validate)) {
                assertEquals(name, error.limit)
                assertEquals(count, error.actual)
            }
        }
        check(binary, ModuleValidationLimits(maxImports = 4), "imports", 5)
        val functions = WatComposer.compose("""(module (import "m" (item "a") (item "b") (func)))""")
        check(functions, ModuleValidationLimits(maxFunctions = 1), "functions", 2)
        check(globals, ModuleValidationLimits(maxGlobals = 3), "globals", 4)
        val empty = WatComposer.compose("""(module (import "m") (import "n" (func (param i64))) (func (type 0)))""")
        assertFailsWith<UnsupportedFeature> { Module.decode(empty) }
        assertEquals(0, Module.decode(empty, ModuleValidationLimits(maxImports = 0), features).imports.size)
    }

    @Test
    fun requireEmptyFieldAndOneByteMarkerAndWellFormedPayload() {
        fun imports(hex: String): ByteArray = "0061736d0100000002".hexToByteArray() +
            byteArrayOf((1 + hex.length / 2).toByte(), 1) + hex.hexToByteArray()
        // Padded zero for the length of the empty field is legal.
        assertEquals(0, Module.decode(imports("0080007f00"), features = features).imports.size)
        for (bad in listOf(
            "0001617f00", "0000ff0000", "00007e05", "00007f01007f",
            "00007f0101ff037f00", "00007e037f000200", "00007f8080808010", "0000",
        )) {
            assertFailsWith<WasmDecodeException>(bad) { Module.decode(imports(bad), features = features) }
        }
        for (group in listOf(
            """(item "x")""", """(item "x" (func)) (func)""", """(item "x") (func ${'$'}foo)""",
            """(item "x" (func i32.const 0))""", """(item "x" (memory 0)) (item "y")""",
            """(item "x" (table 1 funcref (ref.null func)))""", """(func ${'$'}bar)""",
        )) {
            assertFailsWith<WatException>(group) { WatComposer.compose("""(module (import "m" $group))""") }
        }
    }
}

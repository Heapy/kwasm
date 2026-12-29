package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.KwasmException
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.binary.WasmDecodeException
import io.heapy.kwasm.wat.WatComposer
import io.heapy.kwasm.wat.WatException
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class MultibyteArrayTest {
    private val features = ModuleFeatures(multibyteArrayAccess = true)

    @Test
    fun typeIndexPrecedesTheOffsetAndALaneFollowsIt() {
        // wasm-tools 1.264.0 parse
        for ((fields, hex) in listOf(
            """(type (array (mut i8))) (func (param (ref 0) i32) (result i32)
               local.get 0 local.get 1 i32.load (type 0) offset=7 align=2)""" to
                "0061736d01000000010b025e7801600264007f017f030201010a0c010a0020002001282100070b",
            """(type (array (mut f32))) (func (param (ref null 0) i32 v128) (result v128)
               (v128.load64_lane (type 0) offset=4294967295 align=1 1 (local.get 0) (local.get 1) (local.get 2)))""" to
                "0061736d01000000010c025e7d01600363007f7b017b030201010a14011200200020012002fd572000ffffffff0f010b",
            """(type (array (mut i16))) (func (param (ref 0) i32 f32)
               (f32.store (type 0) align=2 (local.get 0) (local.get 1) (local.get 2)))""" to
                "0061736d01000000010b025e7701600364007f7d00030201010a0e010c00200020012002382100000b",
        )) {
            val bytes = WatComposer.compose("(module $fields)")
            assertContentEquals(hex.hexToByteArray(), bytes)
            assertFailsWith<KwasmException> { Module.decode(bytes) }
            val module = Module.decode(bytes, features = features)
            assertFailsWith<UnsupportedFeature> { ModuleValidator.validate(module) }
        }
        val binary = WatComposer.compose("(module (type (array i8)) (func unreachable i32.load (type 0) drop))")
        assertEquals(0x22, binary[binary.lastIndex - 4].toInt())
        for (flags in listOf(0x62, 0x32)) {
            val malformed = binary.copyOf().apply { this[lastIndex - 4] = flags.toByte() }
            assertFailsWith<WasmDecodeException> { Module.decode(malformed, features = features) }
        }
    }

    @Test
    fun referencesMutabilityAddressAndImmediatesAreChecked() {
        val fields = "(type (array i8)) (type (array (mut externref))) (type (struct)) (memory 1)"
        for (body in listOf(
            "unreachable i32.store (type 0)", "unreachable v128.store8_lane (type 0) 0",
            "unreachable i32.load (type 1) drop", "unreachable i32.load (type 2) drop",
            "unreachable i32.load (type 9) drop", "unreachable i32.load (type 0) align=8 drop",
            "unreachable v128.load32_lane (type 0) 4 drop",
            "ref.null 0 i64.const 0 i32.load (type 0) drop", "i32.const 0 i32.load (type 0) drop",
            "ref.null 1 i32.const 0 i32.load (type 0) drop",
        )) {
            val bytes = WatComposer.compose("(module $fields (func $body))")
            assertFailsWith<InvalidModule>(body) { Module.decode(bytes, features = features) }
        }
        for (args in listOf("0 (type 0)", "(type 0) 0", "(type 0) offset=4294967296",
            "(type 0) (type 1)", "(type 0 1)", "(type 0) align=65536")) {
            assertFailsWith<WatException>(args) { WatComposer.compose("(module $fields (func i32.load $args))") }
        }
    }

    @Test
    fun aFaultInTheHighHalfCannotPublishTheLowHalf(): Unit = runBlocking {
        val bytes = WatComposer.compose("""
            (module
              (type @a (array (mut i16)))
              (func (export "new") (result (ref @a))
                i32.const 0x1234 i32.const 10 array.new @a)
              (func (export "write") (param (ref null @a) i32)
                local.get 0 local.get 1 v128.const i64x2 -1 -1 v128.store (type @a) offset=1))
        """.replace('@', '$'))
        val module = Module.decode(bytes, features = features)
        for (step in listOf(false, true)) {
            val store = Store(StoreConfig(
                fuelEnabled = true, initialFuel = 50, instructionCosts = if (step) InstructionCostTable { 1L } else null,
            ))
            try {
                val guest = Instance(store, module, ResolvedImports())
                val ref = guest.invoke("new").single() as Value.Ref.Gc
                val array = ref.value as ArrayObject
                fun contents() = ByteArray(20).also { array.writeSnapshotBytes(it, 0) }
                val before = "3412".repeat(10).hexToByteArray()
                for ((arg, index) in listOf(ref to 4, ref to -1, Value.Ref.Gc(null) to -1)) {
                    val fuel = store.fuel
                    val trap = assertFailsWith<WasmTrap> { guest.invoke("write", listOf(arg, Value.I32(index))) }
                    assertEquals(if (arg.value == null) TrapKind.NULL_REFERENCE else TrapKind.ARRAY_OUT_OF_BOUNDS, trap.kind)
                    assertEquals(3, trap.guestStack.first().instructionIndex)
                    assertEquals(fuel - 4L, store.fuel)
                    assertContentEquals(before, contents())
                }
                guest.invoke("write", listOf(ref, Value.I32(3)))
                assertContentEquals(before.apply { fill(-1, 4) }, contents())
            } finally {
                store.cancel()
            }
        }
    }
}

package io.heapy.kwasm.component

import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.ValType
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class Memory64Test {
    private val high = 1L shl 32

    private fun exercise(block: suspend ComponentInstance.(CanonicalABI) -> Unit): Unit = runBlocking {
        val c = Component.decode(fixture("strings64"))
        val i = ComponentLinker().defineFunction("reverse", "(names:list(list(string)))->list(list(string))") {
            (it.single() as List<*>).reversed()
        }.instantiate(c)
        try {
            val def = c.plan.steps.first { it.second is Lift }.second as Lift
            i.block(CanonicalABI(CallScope(i.runtime.activations.single()), def.options))
        } finally {
            i.close()
            i.store.cancel()
        }
    }

    @Test
    fun liftAndLowerAboveFourGiB() = exercise {
        for (export in listOf("utf", "wide", "compact")) {
            for (s in listOf("", "Café", "Ж😀\u0000")) assertEquals(s, call(export, arguments = listOf(s)))
        }
        assertEquals(4L, call("tag", arguments = listOf("Café")))
        assertEquals(Long.MIN_VALUE or 3L, call("tag", arguments = listOf("旅😀")))
        assertEquals(48, call("tail", arguments = List(17) { it * 3 }))
        val names = listOf(listOf("alpha", "お茶"), emptyList(), listOf("😀", "1048576", ""))
        assertEquals(names.reversed(), call("run", arguments = listOf(names)))
        assertEquals(10, call("count"))
    }

    @Test
    fun layoutsDependOnTheAdapterAndTheSelectedVariant() = exercise { abi ->
        val text = Wire(Kind.STRING)
        val choice = Wire(Kind.VARIANT, listOf(Wire(Kind.F32), text), listOf("f", "s"))
        val pair = Wire(Kind.TUPLE, listOf(Wire(Kind.U8), choice, Wire(Kind.U16)))
        assertContentEquals(intArrayOf(0, 4, 16), pair.layout(Pointer.P32).offsets)
        assertContentEquals(intArrayOf(0, 8, 32), pair.layout(Pointer.P64).offsets)
        assertEquals(40, pair.layout(Pointer.P64).size)
        assertEquals(listOf(ValType.I32, ValType.I64, ValType.I64), choice.layout(Pointer.P64).flat)
        val f = ComponentVariant("f", -0.5f)
        val s = ComponentVariant("s", "above")
        runtime.execute {
            val flat = abi.lower(choice, f, 16)
            assertEquals(Value.I64((-0.5f).toBits().toUInt().toLong()), flat[1])
            assertEquals(f, abi.lift(choice, flat, 16))
            assertTrue((abi.lower(choice, s, 16)[1] as Value.I64).v > high)
            val values = listOf(listOf(255, s, 19), listOf(128, f, 20))
            val items = Wire(Kind.LIST, listOf(pair))
            val ptr = abi.lower(items, values, 1)
            assertTrue((ptr.single() as Value.I64).v > high)
            assertEquals(values, abi.lift(items, ptr, 1))
            val map = Wire(Kind.MAP, listOf(text, text))
            val data = linkedMapOf("a" to "ß", "b" to "🎵")
            assertEquals(data, abi.lift(map, abi.lower(map, data, 16), 16))
        }
    }

    @Test
    fun largeInvalidAddressesAndCountsNeverWrapIntoLowMemory() = exercise { abi ->
        val text = Wire(Kind.STRING)
        val list = Wire(Kind.LIST, listOf(Wire(Kind.U8)))
        runtime.execute {
            for (type in listOf(text, list)) {
                for (n in listOf(-1L, high, high + 1, Long.MAX_VALUE)) {
                    assertFailsWith<ComponentTrap> { abi.lift(type, listOf(Value.I64(0), Value.I64(n)), 16) }
                }
                assertFailsWith<WasmTrap> { abi.lift(type, listOf(Value.I64(-1), Value.I64(1)), 16) }
                assertFailsWith<WasmTrap> { abi.lift(type, listOf(Value.I64(high * 2), Value.I64(0)), 16) }
                assertFailsWith<ComponentTrap> { abi.load(type, high + 4) }
            }
        }
        assertFailsWith<ComponentTrap> { call("bad-len") }
        assertFailsWith<WasmTrap> { call("overrun") }
    }

    @Test
    fun wideBuffersKeepTheCanonicalEventPayload(): Unit = runBlocking {
        val c = Component.decode(fixture("channel64"))
        val i = ComponentLinker().instantiate(c)
        try {
            i.runtime.execute {
                val frame = i.runtime.activations.single()
                val read = c.plan.steps.map { it.second }.filterIsInstance<Builtin>().single { it.op == 0x0f }
                val new = frame.channel(Builtin(0x0e, data = read.data), emptyList()).single().bits()
                val id = Value.I32(new.toInt())
                assertFailsWith<ComponentTrap> {
                    frame.channel(read, listOf(id, Value.I64(high), Value.I64(high + 1)))
                }
                assertEquals(listOf(Value.I64(0xffff_ffffL)), frame.channel(read, listOf(id, Value.I64(high), Value.I64(7))))
                val end = frame.handles[id.v] as ChannelEnd
                assertEquals(high, end.buffer?.address)
                val drop = Builtin(0x14, data = read.data)
                frame.channel(drop, listOf(Value.I32((new ushr 32).toInt())))
                assertEquals(1, end.take().payload)
                frame.channel(Builtin(0x13, data = read.data), listOf(id))
            }
        } finally {
            i.close()
            i.store.cancel()
        }
    }

    @Test
    fun threadTableIndexClosureAndLocalStorageHaveIndependentWidths(): Unit = runBlocking {
        val i = ComponentLinker().instantiate(Component.decode(fixture("table64")))
        try {
            assertEquals(3L * high + 9, i.call("run", arguments = listOf(0L)))
            assertFailsWith<ComponentTrap> { i.call("run", arguments = listOf(high)) }
        } finally {
            i.close()
            i.store.cancel()
        }
    }
}

package io.heapy.kwasm.component

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.KwasmException
import kotlinx.coroutines.*
import kotlin.test.*

class StartTest {
    private val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 10_000)

    @Test
    fun rejectWrongArgumentsResultArityAndNonlinearUseBeforeLinking() {
        for (error in listOf("arity", "type", "result", "double", "unused", "index")) {
            assertFailsWith<KwasmException>(error) { Component.decode(fixture("start-$error.bad")) }
        }
    }

    @Test
    fun preflightThenInitializeInDefinitionOrderAndRestoreWithoutReplay(): Unit = runBlocking {
        val c = Component.decode(fixture("initialization"))
        val notes = mutableListOf<Int>()
        fun host(n: Any) = ComponentLinker().defineFunction("note", "(n:u32)->_") {
            notes.add(it.single() as Int)
            Unit
        }.defineValue("seed", "u32", n)
        val invalid = Store(config)
        try {
            assertFailsWith<ComponentTrap> { host("wrong").instantiate(c, invalid) }
            assertTrue(notes.isEmpty())
        } finally {
            invalid.cancel()
        }
        val original = host(41).instantiate(c, Store(config))
        try {
            assertEquals(listOf(1, 42, 3), notes)
            assertEquals(42, original.call("get"))
            val snapshot = original.captureSnapshot()
            val restored = host(50).restore(c, snapshot, config)
            try {
                assertContentEquals(snapshot, restored.captureSnapshot())
                assertEquals(42, restored.call("get"))
                assertEquals(42, restored.takeValue("answer"))
                assertFailsWith<ComponentTrap> { restored.takeValue("answer") }
                val consumed = host(7).restore(c, restored.captureSnapshot(), config)
                try {
                    assertFailsWith<ComponentTrap> { consumed.takeValue("answer") }
                    assertEquals(42, consumed.call("get"))
                } finally {
                    consumed.close()
                    consumed.store.cancel()
                }
            } finally {
                restored.close()
                restored.store.cancel()
            }
            assertEquals(listOf(1, 42, 3), notes)
            assertEquals(42, original.takeValue("answer"))
        } finally {
            original.close()
            original.store.cancel()
        }
    }

    @Test
    fun nestedAsyncStartFeedsTheNextInitializer(): Unit = runBlocking {
        val log = mutableListOf<String>()
        val c = Component.decode(fixture("start-nested"))
        val host = ComponentLinker().defineValue("source", "string", "ok")
            .defineFunction("init", "async (n:string)->string") {
                val input = it.single() as String
                log.add(input)
                yield()
                "$input!"
            }.defineFunction("show", "(title:string)->_") {
                log.add(it.single() as String)
                Unit
            }
        val i = host.instantiate(c)
        i.close()
        i.store.cancel()
        assertEquals(listOf("ok", "ok!"), log)
    }

    @Test
    fun ownedValueMovesOnceOrIsDroppedOnShutdown(): Unit = runBlocking {
        val drops = mutableListOf<Int>()
        val host = ComponentLinker().defineFunction("note", "(n:u32)->_") {
            drops.add(it.single() as Int)
            Unit
        }
        val c = Component.decode(fixture("start-own"))
        val i = host.instantiate(c, Store(config))
        val r = host.restore(c, i.captureSnapshot(), config)
        try {
            val value = r.takeValue("initial") as ComponentResource
            assertTrue(drops.isEmpty())
            value.drop()
            assertEquals(listOf(42), drops)
        } finally {
            r.close()
            i.close()
            i.store.cancel()
            r.store.cancel()
        }
        assertEquals(listOf(42, 42), drops)
    }

    @Test
    fun unclaimedStreamRetainsItsPeerAndTheOriginalWrite(): Unit = runBlocking {
        withTimeout(5_000) {
            val host = ComponentLinker()
            val c = Component.decode(fixture("start-stream"))
            val i = host.instantiate(c, Store(config))
            val restored = host.restore(c, i.captureSnapshot(), config)
            for (instance in listOf(restored, i)) {
                try {
                    val stream = instance.takeValue("bytes") as ComponentStream
                    assertEquals(listOf(97, 98), stream.read(2))
                    assertEquals(listOf(99), stream.read(1))
                    assertEquals(3 * 16 + 2, instance.call("finish"))
                    assertNull(stream.read(4))
                    stream.drop()
                    assertTrue(instance.runtime.owners.isEmpty())
                    assertFailsWith<ComponentTrap> { instance.takeValue("bytes") }
                } finally {
                    instance.close()
                    instance.store.cancel()
                }
            }
        }
    }

    @Test
    fun failedLaterInitializerDropsTheAlreadyProducedResource(): Unit = runBlocking {
        val store = Store(config)
        var drops = 0
        val host = ComponentLinker().defineType("token", "token")
            .defineFunction("issue", "()->own(token)") {
                object : ComponentResource { override suspend fun drop() { drops++ } }
            }
        try {
            assertFailsWith<WasmTrap> { host.instantiate(Component.decode(fixture("start-cleanup")), store) }
            assertEquals(1, drops)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun draftSupportsSeveralStartsAndInlineValuesInOneComponent(): Unit = runBlocking {
        // A value section containing one u32, then two applications of the same imported function.
        val header = "0061736d0d000100"
        val signature = "07080140010178790079"
        val import = "0a06010001660100"
        val literal = "0c0401790128"
        val calls = "090400010001090400010101"
        val export = "0b0701000178020200"
        val c = Component.decode((header + signature + import + literal + calls + export).hexToByteArray())
        val i = ComponentLinker().defineFunction("f", "(x:u32)->u32") { (it.single() as Int) + 1 }.instantiate(c)
        try {
            assertEquals(42, i.takeValue("x"))
        } finally {
            i.close()
            i.store.cancel()
        }
        for (bad in listOf("0c050179022800", "0c04017f0102", "0c060179058000")) {
            assertFailsWith<KwasmException> { Component.decode((header + bad + "0b0701000178020000").hexToByteArray()) }
        }
    }

    @Test
    fun valueFormatRejectsNoncanonicalOrOverBudgetData() {
        val t = Wire(Kind.TUPLE, listOf(
            Wire(Kind.S8), Wire(Kind.U8), Wire(Kind.S16), Wire(Kind.U16), Wire(Kind.S32), Wire(Kind.U32),
            Wire(Kind.S64), Wire(Kind.U64), Wire(Kind.CHAR), Wire(Kind.STRING), Wire(Kind.F32), Wire(Kind.F64),
            Wire(Kind.LIST, listOf(Wire(Kind.S32))), Wire(Kind.MAP, listOf(Wire(Kind.STRING), Wire(Kind.S16))),
            Wire(Kind.OPTION, listOf(Wire(Kind.BOOL))),
        ))
        val v = listOf(-128, 255, -32768, 65535, Int.MIN_VALUE, -1, Long.MIN_VALUE, -1L, 0x10ffff, "ɣ😀",
            Float.NaN, -0.0, listOf(64, -64, 127, -128), mapOf("abc" to 123), ComponentVariant("some", false))
        val limits = ComponentLimits()
        val data = ValueWriter(limits).encode(t, v)
        assertEquals(v, readLiteral(t, data, limits))
        assertFailsWith<KwasmException> { readLiteral(t, data, limits.copy(maxElements = 3)) }
        assertFailsWith<KwasmException> { readLiteral(Wire(Kind.F32), "0100c07f".hexToByteArray(), limits) }
        assertFailsWith<KwasmException> { readLiteral(Wire(Kind.CHAR), "eda080".hexToByteArray(), limits) }
        assertFailsWith<KwasmException> { readLiteral(Wire(Kind.U16), "80808000".hexToByteArray(), limits) }
        assertFailsWith<ComponentTrap> { ValueWriter(limits.copy(maxTransferBytes = data.size - 1)).encode(t, v) }
    }
}

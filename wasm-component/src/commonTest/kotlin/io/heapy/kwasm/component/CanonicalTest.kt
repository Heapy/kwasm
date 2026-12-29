package io.heapy.kwasm.component

import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.ValType
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CanonicalTest {
    private fun exercise(block: suspend CanonicalABI.() -> Unit) = runBlocking {
        val c = Component.decode(fixture("strings"))
        val i = ComponentLinker().instantiate(c)
        try {
            val options = c.plan.steps.first { it.second is Lift }.second as Lift
            val abi = CanonicalABI(CallScope(i.runtime.activations.single()), options.options)
            i.runtime.execute { abi.block() }
        } finally {
            i.close()
            i.store.cancel()
        }
    }

    @Test
    fun directAndIndirectNestedValues() = exercise {
        val record = Wire(Kind.RECORD, listOf(Wire(Kind.S8), Wire(Kind.U64)), listOf("small", "big"))
        val flags = Wire(Kind.FLAGS, names = List(32) { "n$it" })
        val tuple = Wire(Kind.TUPLE, listOf(
            record, flags, Wire(Kind.LIST, listOf(Wire(Kind.S16))), Wire(Kind.MAP, listOf(Wire(Kind.U8), Wire(Kind.STRING))),
            Wire(Kind.OPTION, listOf(Wire(Kind.BOOL))), Wire(Kind.CHAR), Wire(Kind.ENUM, names = listOf("a", "b")),
        ))
        val value = listOf(
            ComponentRecord("small" to -1, "big" to Long.MIN_VALUE), setOf("n0", "n31"), listOf(-17, 200),
            linkedMapOf(5 to "☕", 255 to ""), ComponentVariant("some", false), 0x10ffff, "b",
        )
        assertEquals(16, record.layout(Pointer.P32).size)
        assertContentEquals(intArrayOf(0, 8), record.layout(Pointer.P32).offsets)
        assertEquals(value, lift(tuple, lower(tuple, value, 16), 16))
        assertEquals(value, lift(tuple, lower(tuple, value, 1), 1))
        assertEquals(emptyList(), lower(tuple, value, 1, out = 128))
        assertEquals(value, load(tuple, 128))
        val many = Wire(Kind.TUPLE, List(17) { Wire(Kind.U16) })
        val data = List(17) { it * 3 }
        val pointer = lower(many, data, 16)
        assertEquals(1, pointer.size)
        assertEquals(data, lift(many, pointer, 16))
    }

    @Test
    fun variantSlotsJoinRawBitsAndZeroUnusedLanes() = exercise {
        val a = Wire(Kind.TUPLE, listOf(Wire(Kind.F32), Wire(Kind.S32)))
        val t = Wire(Kind.VARIANT, listOf(a, Wire(Kind.F64), Wire.unit), listOf("a", "b", "c"))
        assertEquals(listOf(ValType.I32, ValType.I64, ValType.I32), t.layout(Pointer.P32).flat)
        val v = ComponentVariant("a", listOf(-0.25f, -7))
        val flat = lower(t, v, 16)
        assertEquals(Value.I64((-0.25f).toBits().toUInt().toLong()), flat[1])
        assertEquals(v, lift(t, flat, 16))
        assertEquals(listOf(Value.I32(2), Value.I64(0), Value.I32(0)), lower(t, ComponentVariant("c"), 16))
        val b = ComponentVariant("b", Double.NEGATIVE_INFINITY)
        assertEquals(b, lift(t, lower(t, b, 1), 1))
        assertEquals(Float.NaN.toBits(), (lift(Wire(Kind.F32), listOf(Value.F32(Float.fromBits(0x7f800123))), 1) as Float).toRawBits())
        assertFailsWith<ComponentTrap> { lift(t, listOf(Value.I32(3)), 16) }
    }

    @Test
    fun checkWireAndHostRangesBeforeAllocation() = exercise {
        val s = Wire(Kind.STRING)
        val m = storage.memory
        m.storeByte(0, 0xc0)
        assertFailsWith<ComponentTrap> { lift(s, listOf(Value.I32(0), Value.I32(1)), 16) }
        assertFailsWith<ComponentTrap> { lift(s, listOf(Value.I32(0), Value.I32(-1)), 16) }
        assertFailsWith<WasmTrap> { lift(s, listOf(Value.I32(-1), Value.I32(0)), 16) }
        assertFailsWith<ComponentTrap> { lift(Wire(Kind.CHAR), listOf(Value.I32(0xd800)), 1) }
        assertFailsWith<ComponentTrap> { lower(Wire(Kind.U8), 256, 1) }
        assertFailsWith<ComponentTrap> { lower(Wire(Kind.S16), -32769, 1) }
        assertEquals(-1, lift(Wire(Kind.S8), listOf(Value.I32(0x1ff)), 1))
        assertEquals(65535, lift(Wire(Kind.U16), listOf(Value.I32(-1)), 1))
        assertEquals(true, lift(Wire(Kind.BOOL), listOf(Value.I32(-2)), 1))
        val list = Wire(Kind.LIST, listOf(Wire(Kind.U64)))
        assertFailsWith<ComponentTrap> { lift(list, listOf(Value.I32(3), Value.I32(1)), 2) }
        assertFailsWith<ComponentTrap> { lift(list, listOf(Value.I32(0), Value.I32(Int.MAX_VALUE)), 2) }
    }

    @Test
    fun borrowedHandlesCannotEscapeOrInvalidateTheirLender() = exercise {
        val r = Resource("token")
        val own = Wire(Kind.OWN, resource = r)
        val borrow = Wire(Kind.BORROW, resource = r)
        var drops = 0
        val resource = object : ComponentResource {
            override suspend fun drop() { drops++ }
        }
        val id = scope.lower(own, resource)
        scope.transfer()
        val call = CallScope(frame)
        assertSame(resource, call.lift(borrow, id))
        assertFailsWith<ComponentTrap> { frame.handles.remove(id) }
        val borrowed = call.lower(borrow, resource)
        assertFailsWith<ComponentTrap> { call.lift(own, borrowed) }
        assertFailsWith<ComponentTrap> { call.finish(success = true) }
        assertFailsWith<ComponentTrap> { frame.handles[borrowed] }
        assertSame(resource, scope.lift(own, id))
        scope.finish(success = false)
        assertEquals(1, drops)
    }

    @Test
    fun failedTransferReleasesOnlyNewlyOwnedResources() = exercise {
        val t = Wire(Kind.OWN, resource = Resource("token"))
        var drops = 0
        val value = object : ComponentResource {
            override suspend fun drop() { drops++ }
        }
        assertFailsWith<ComponentTrap> {
            scope.use {
                lower(Wire(Kind.TUPLE, listOf(t, Wire(Kind.S8))), listOf(value, 128), 16)
            }
        }
        assertEquals(1, drops)
        val handles = HandleTable(ComponentRuntime(
            Component.decode(fixture("sync-p2"), ComponentLimits(maxHandles = 1)), frame.runtime.store,
        ))
        val first = handles.add(Handle(Ticket()))
        assertFailsWith<ComponentTrap> { handles.add(Handle(Ticket())) }
        handles.remove(first)
        assertEquals(first, handles.add(Handle(Ticket())))
        handles.close()
    }

    @Test
    fun aliasesInFailedTransferRunEachDestructorOnceEvenAfterFailure() = exercise {
        val own = Wire(Kind.OWN, resource = Resource("token"))
        val destroyed = mutableListOf<Int>()
        class Token(val id: Int) : ComponentResource {
            override suspend fun drop() {
                destroyed += id
                if (id == 1) error("cleanup")
            }
        }
        val a = Token(1)
        val b = Token(2)
        val duplicate = assertFailsWith<ComponentTrap> {
            scope.use {
                lower(Wire(Kind.TUPLE, listOf(own, own, own)), listOf(a, b, a), 16)
            }
        }
        assertEquals(listOf(1, 2), destroyed.sorted())
        assertEquals("cleanup", duplicate.suppressedExceptions.single().message)
        assertTrue(scope.settled)
        assertTrue(frame.runtime.owners.isEmpty())
    }

    @Test
    fun handleIdentityDoesNotInvokeHostEqualityOrHashing() = exercise {
        class Token : ComponentResource {
            override fun hashCode(): Int = error("user hash")
            override fun equals(other: Any?): Boolean = error("user equality")
        }
        val a = Token()
        val b = Token()
        val own = Wire(Kind.OWN, resource = Resource("token"))
        val first = scope.lower(own, a)
        val second = scope.lower(own, b)
        scope.transfer()
        assertSame(a, scope.lift(own, first))
        assertSame(b, scope.lift(own, second))
        scope.finish(success = true)
        assertTrue(frame.runtime.owners.isEmpty())
    }

    private class Ticket : ComponentResource
}

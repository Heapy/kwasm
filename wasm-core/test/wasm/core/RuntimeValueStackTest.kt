package io.heapy.kwasm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RuntimeValueStackTest {
    @Test
    fun selectKeepsReferenceIdentity() {
        val first = Value.Ref.Host(Any())
        val second = Value.Ref.Host(Any())

        val keepFirst = RuntimeValueStack()
        keepFirst.addLast(first)
        keepFirst.addLast(second)
        keepFirst.selectLast(keepFirst = true)

        val keepSecond = RuntimeValueStack()
        keepSecond.addLast(first)
        keepSecond.addLast(second)
        keepSecond.selectLast(keepFirst = false)

        assertEquals(1, keepFirst.size)
        assertEquals(1, keepSecond.size)
        assertSame(first, keepFirst.last())
        assertSame(second, keepSecond.last())
    }

    @Test
    fun selectPreservesTheNanPayload() {
        val signalling = Float.fromBits(0x7F80_0001.toInt())
        val quiet = Float.fromBits(0x7FC0_1234)

        val stack = RuntimeValueStack()
        stack.addLastF32(signalling)
        stack.addLastF32(quiet)
        stack.selectLast(keepFirst = true)

        assertEquals(signalling.toRawBits(), stack.removeLastF32().toRawBits())
    }

    @Test
    fun numericBitsPopReturnsTheStoredRawBits() {
        val stack = RuntimeValueStack()
        stack.addLastF64(Double.fromBits(0x7FF8_0000_0000_ABCDuL.toLong()))
        stack.addLastI32(Int.MIN_VALUE)

        assertEquals(Int.MIN_VALUE, stack.removeLastNumericBits().toInt())
        assertEquals(0x7FF8_0000_0000_ABCDuL.toLong(), stack.removeLastNumericBits())
        assertEquals(0, stack.size)
    }

    @Test
    fun numericBitsPopRejectsAReferenceSlot() {
        val stack = RuntimeValueStack()
        stack.addLast(Value.Ref.Host(Any()))

        if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
            assertFailsWith<IllegalStateException> { stack.removeLastNumericBits() }
        }
    }

    @Test
    fun dropLastReleasesExactlyTheRequestedSlots() {
        val stack = RuntimeValueStack()
        val kept = Value.Ref.Host(Any())
        stack.addLast(kept)
        stack.addLastI32(1)
        stack.addLast(Value.Ref.Host(Any()))
        stack.addLastI64(2)

        stack.dropLast(3)

        assertEquals(1, stack.size)
        assertSame(kept, stack.last())
        assertFailsWith<IllegalStateException> { stack.dropLast(2) }
    }

    @Test
    fun reserveGrowsTheBackingArraysAndLeavesSizeAlone() {
        val stack = RuntimeValueStack(initialCapacity = 4)
        stack.addLastI32(7)

        stack.reserve(100)

        assertEquals(1, stack.size)
        assertEquals(Value.I32(7), stack.last())
        assertTrue(stack.capacity >= 100, "capacity ${stack.capacity} is below the reservation")

        stack.reserve(1)

        assertEquals(1, stack.size)
        assertTrue(stack.capacity >= 100, "a smaller reservation shrank the capacity")
    }

    @Test
    fun objectStorageFollowsMovesAndGrowthOnBothStacks() {
        val source = RuntimeValueStack(initialCapacity = 0)
        val target = RuntimeValueStack(initialCapacity = 1)
        val host = Value.Ref.Host(Any())
        source.addLastI32(-1)
        source.addLast(host)
        source.addLastF64(-0.0)
        target.addLastI64(-2L)
        source.moveTopTo(target, 2)
        assertSame(host, target[1])
        assertEquals((-0.0).toRawBits(), target.removeLastF64().toRawBits())
        target.reserve(128)
        target.copyTo(1, source, 0)
        assertSame(host, source[0])
        target.copyTo(0, source, 0)
        assertEquals(Value.I64(-2L), source[0])
        source.copyTo(0, target, 1)
        target.copyTo(1, target)
        assertEquals(List(3) { Value.I64(-2L) }, target.toList())
        source.addLast(host)
        source.moveLastTo(target, 1)
        target.retainTopAt(0, 2)
        assertSame(host, target[0])
        assertEquals(Value.I64(-2L), target[1])
    }

    @Test
    fun invalidRangesAreRejectedBeforeAllocatingOrReadingSlots() {
        val stack = RuntimeValueStack()
        stack.addLastI32(42)
        assertFailsWith<IllegalStateException> { stack.toList(Int.MAX_VALUE, 2) }
        assertFailsWith<IllegalStateException> { stack.toList(1, Int.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { stack.reserve(-1) }
        assertEquals(emptyList(), stack.toList(1, 0))
        assertEquals(Value.I32(42), stack.last())
    }
}

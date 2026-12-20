package io.heapy.kwasm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RuntimeValueStackTest {
    @Test
    fun vectorWordsStayTogetherThroughOverlappingCopiesAndSlotReuse() {
        val stack = RuntimeValueStack(1)
        val locals = RuntimeValueStack(0)
        repeat(5) { stack.addLastI64(it.toLong()) }
        assertEquals(0, stack.vectorCapacity)
        stack.truncate(1)
        for (i in 1L..8L) stack.addLastV128(i, i.inv())
        assertEquals(stack.capacity, stack.vectorCapacity)
        stack.retainTopAt(0, 8)
        stack.moveTopTo(locals, 4)
        for (i in 0..3) {
            val word = i.toLong() + 1
            assertEquals(vector(word, word.inv()), stack[i])
            assertEquals(vector(word + 4, (word + 4).inv()), locals[i])
        }
        locals.copyTo(2, stack, 1)
        assertEquals(vector(7, 7L.inv()), stack[1])
        stack.selectLast(keepFirst = false)
        assertEquals(vector(4, 4L.inv()), stack.last())
        stack.clear()
        stack.addLastI64(0)
        stack.addLastV128(90, 91)
        stack.moveLastTo(locals, 0)
        assertEquals(vector(90, 91), locals[0])
        assertEquals(Value.I64(0), stack.removeLast())
        stack.addLastV128(0, 0)
        assertEquals(vector(0, 0), stack.removeLast())
    }

    @Test
    fun canonicalizationOnlyChangesNaNsInTheTopFloatSlot() {
        val stack = RuntimeValueStack(initialCapacity = 1)
        stack.canonicalizeTopNaN()
        val payload = 0xffc1_2345u.toInt()
        stack.addLastF32(Float.fromBits(payload))
        val ref = Value.Ref.Host(Any())
        stack.addLast(ref)
        stack.canonicalizeTopNaN()
        assertSame(ref, stack.removeLast())
        stack.addLastI32(payload)
        stack.canonicalizeTopNaN()
        assertEquals(payload, stack.removeLastI32())
        stack.addLastI64(-1L)
        stack.canonicalizeTopNaN()
        assertEquals(-1L, stack.removeLastI64())
        stack.addLastI31(-1)
        stack.canonicalizeTopNaN()
        assertEquals(-1, stack.removeLastI31())
        assertEquals(payload, stack.removeLastF32().toRawBits())

        for (value in listOf(-0f, 0f, -1.5f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.MIN_VALUE)) {
            stack.addLastF32(value)
            stack.canonicalizeTopNaN()
            assertEquals(value.toRawBits(), stack.removeLastF32().toRawBits())
        }
        for (value in listOf(-0.0, 0.0, -1.5, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MIN_VALUE)) {
            stack.addLastF64(value)
            stack.canonicalizeTopNaN()
            assertEquals(value.toRawBits(), stack.removeLastF64().toRawBits())
        }
        for (bits in listOf(payload, 0x7f80_0001, -1)) {
            stack.addLastF32(Float.fromBits(bits))
            stack.canonicalizeTopNaN()
            assertEquals(0x7fc0_0000, stack.removeLastF32().toRawBits())
        }
        for (bits in listOf(0xfff8_0000_0000_0012uL.toLong(), 0x7ff0_0000_0000_0001L, -1L)) {
            stack.addLastF64(Double.fromBits(bits))
            stack.canonicalizeTopNaN()
            assertEquals(0x7ff8_0000_0000_0000L, stack.removeLastF64().toRawBits())
        }
    }

    @Test
    fun i31ReferencesUseSignedValuesAndRejectUnrepresentableHostInputs() {
        for (invalid in listOf(Int.MIN_VALUE, -0x4000_0001, 0x4000_0000, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { Value.Ref.I31(invalid) }
        }
        for (value in listOf(-0x4000_0000, -1, 0, 0x3fff_ffff)) {
            assertEquals(value, Value.Ref.I31(value).value)
        }
    }

    @Test
    fun signedI31BitsSurviveSlotMovesSelectAndMaterialization() {
        val stack = RuntimeValueStack(initialCapacity = 1)
        val locals = RuntimeValueStack(initialCapacity = 1)
        val obj = Value.Ref.Host(Any())
        locals.addLast(obj)
        for (input in listOf(Int.MIN_VALUE, -1, 0, 0x3fff_ffff, 0x4000_0000, Int.MAX_VALUE)) {
            val value = input shl 1 shr 1
            stack.addLastI31(input)
            assertFalse(stack.lastIsNullRef())
            if (CHECK_VALIDATED_TYPED_STACK_TAGS) {
                assertFailsWith<IllegalStateException> { stack.removeLastNumericBits() }
            }
            stack.moveLastTo(locals, 0)
            assertEquals(Value.Ref.I31(value), locals[0])
            stack.addLast(obj)
            locals.copyTo(0, stack)
            stack.selectLast(keepFirst = false)
            assertEquals(listOf(Value.Ref.I31(value)), stack.toList())
            assertEquals(value, stack.removeLastI31())
        }
    }

    @Test
    fun referenceComparisonDistinguishesZeroNullAndOtherReferences() {
        val stack = RuntimeValueStack()
        fun equal(left: Value.Ref, right: Value.Ref): Boolean {
            stack.addLast(left)
            stack.addLast(right)
            return stack.removeLastRefsEqual().also { assertEquals(0, stack.size) }
        }
        val zero = Value.Ref.I31(0)
        val other = Value.Ref.Host(Any())
        assertTrue(equal(zero, Value.Ref.I31(0)))
        assertTrue(equal(other, other))
        assertTrue(equal(Value.NULL_GC, Value.NULL_GC))
        assertFalse(equal(Value.Ref.I31(-1), zero))
        assertFalse(equal(zero, Value.NULL_GC))
        assertFalse(equal(other, zero))
        stack.addLast(Value.NULL_GC)
        assertTrue(stack.lastIsNullRef())
        assertEquals(TrapKind.NULL_REFERENCE, assertFailsWith<WasmTrap> { stack.removeLastI31() }.kind)
        stack.addLast(other)
        assertEquals(TrapKind.CAST_FAILURE, assertFailsWith<WasmTrap> { stack.removeLastI31() }.kind)
    }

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
    fun retainingResultsAlreadyAtTheBasePreservesReferencesAndRawBits() {
        val stack = RuntimeValueStack()
        val host = Value.Ref.Host(Any())
        stack.addLastI32(17)
        stack.addLast(host)
        stack.addLastF64(-0.0)
        stack.retainTopAt(1, 2)
        stack.retainTopAt(3, 0)
        assertFailsWith<IllegalStateException> { stack.retainTopAt(2, 2) }
        assertFailsWith<IllegalArgumentException> { stack.retainTopAt(4, -1) }
        assertEquals((-0.0).toRawBits(), stack.removeLastF64().toRawBits())
        assertSame(host, stack.removeLast())
        assertEquals(17, stack.removeLastI32())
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

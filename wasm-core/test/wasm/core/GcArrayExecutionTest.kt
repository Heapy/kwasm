package io.heapy.kwasm

import io.heapy.kwasm.binary.*
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class GcArrayExecutionTest {
    @Test
    fun fixedArrayChecksConcreteOperandsEvenOnUnreachablePaths() {
        fun validate(count: Int, vararg prefix: Instr) = build {
            types += ArrayType(FieldType(StorageType.I8, Mutability.VAR))
            types += FuncType(emptyList(), emptyList())
            functions += Function(1, emptyList(), prefix.toList() + ArrayNewFixed(0, count.toUInt()) + Drop())
        }
        validate(2, I32Const(1), I32Const(2))
        validate(Int.MAX_VALUE, Unreachable, I32Const(1))
        assertFailsWith<InvalidModule> { validate(Int.MAX_VALUE, Unreachable, F32Const(1f)) }
        assertFailsWith<InvalidModule> { validate(2, I32Const(1)) }
        assertFailsWith<InvalidModule> { validate(-1) }
    }

    @Test
    fun signedAndUnsignedI31ReadsTrapOnNull(): Unit = runBlocking {
        for (read in listOf(I31GetS, I31GetU)) {
            val module = build {
                types += FuncType(emptyList(), listOf(ValType.I32))
                functions += Function(0, emptyList(), listOf(RefNull(HeapType.I31), read))
            }
            assertTrap(TrapKind.NULL_REFERENCE, Instance(module))
        }
    }

    @Test
    fun copyAcceptsImmutableSourcesAndOverlapsInEitherDirection(): Unit = runBlocking {
        val module = build {
            types += ArrayType(FieldType(StorageType.I8, Mutability.VAR))
            types += ArrayType(FieldType(StorageType.I8, Mutability.CONST))
            for (source in 0..1) {
                val destType = RefType(HeapType.Index(0), nullable = true)
                val srcType = RefType(HeapType.Index(source), nullable = true)
                types += FuncType(listOf(destType, ValType.I32, srcType, ValType.I32, ValType.I32), emptyList())
                functions += Function(2 + source, emptyList(), List(5) { LocalGet(it) } + ArrayCopy(0, source))
            }
        }
        val instance = Instance(module)
        val array = instance.newArray(0, 5).also { array -> repeat(5) { array[it] = Value.I32(it) } }
        val ref = Value.Ref.Gc(array)
        suspend fun copy(index: Int, dest: Int, src: Value.Ref, offset: Int, count: Int) {
            instance.invokeFunction(index, listOf(ref, Value.I32(dest), src, Value.I32(offset), Value.I32(count)))
        }
        fun contents() = array.indices.map { array[it].asI32() }
        copy(0, 1, ref, 0, 4)
        assertEquals(listOf(0, 0, 1, 2, 3), contents())
        copy(0, 0, ref, 1, 4)
        assertEquals(listOf(0, 1, 2, 3, 3), contents())
        val source = Value.Ref.Gc(instance.newArray(1, 1).also { it[0] = Value.I32(99) })
        copy(1, 4, source, 0, 1)
        assertEquals(listOf(0, 1, 2, 3, 99), contents())
        assertEquals(TrapKind.ARRAY_OUT_OF_BOUNDS, assertFailsWith<WasmTrap> { copy(1, 0, source, 0, 2) }.kind)
        assertEquals(TrapKind.NULL_REFERENCE, assertFailsWith<WasmTrap> { copy(0, -1, Value.NULL_GC, -1, -1) }.kind)
        assertEquals(listOf(0, 1, 2, 3, 99), contents())
    }

    @Test
    fun copyChecksStorageCovariantlyAndOnlyWritesMutableDestinations() {
        fun copy(src: StorageType, dst: StorageType, mutable: Mutability = Mutability.VAR) = build {
            types += ArrayType(FieldType(dst, mutable))
            types += ArrayType(FieldType(src, Mutability.VAR))
            types += FuncType(emptyList(), emptyList())
            functions += Function(2, emptyList(), listOf(
                RefNull(HeapType.Index(0)), I32Const(0), RefNull(HeapType.Index(1)),
                I32Const(0), I32Const(0), ArrayCopy(0, 1),
            ))
        }
        val any = StorageType.Value(RefType(HeapType.Any, nullable = true))
        val i31 = StorageType.Value(RefType(HeapType.I31, nullable = false))
        copy(i31, any)
        assertFailsWith<InvalidModule> { copy(any, i31) }
        assertFailsWith<InvalidModule> { copy(StorageType.I16, StorageType.I8) }
        assertFailsWith<InvalidModule> { copy(i31, i31, Mutability.CONST) }
    }

    @Test
    fun newFromSegmentsChecksUnsignedRangesBeforeAllocation(): Unit = runBlocking {
        for (op in listOf(ArrayNewData(0, 0), ArrayNewElem(0, 0))) {
            val sourceTrap = if (op is ArrayNewData) TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS else TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS
            val instance = segmentInstance(op)
            for ((offset, count) in listOf(-1 to 0, 0 to -1, 1 to 1, 0 to Int.MAX_VALUE)) {
                assertTrap(sourceTrap, instance, Value.I32(offset), Value.I32(count))
            }
            val end = if (op is ArrayNewData) 4 else 1
            val result = instance.invokeFunction(0, listOf(Value.I32(end), Value.I32(0)))
            assertEquals(0, ((result.single() as Value.Ref.Gc).value as ArrayObject).size)
        }
    }

    @Test
    fun initChecksArrayAndSegmentSeparatelyBeforeWriting(): Unit = runBlocking {
        for (op in listOf(ArrayInitData(0, 0), ArrayInitElem(0, 0))) {
            val instance = segmentInstance(op)
            val sourceTrap = if (op is ArrayInitData) TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS else TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS
            val initial = if (op is ArrayInitData) Value.I32(8) else Value.NULL_FUNC
            val array = instance.newArray(0, 2).also { it.fill(initial) }
            val dest = Value.Ref.Gc(array)
            assertTrap(TrapKind.NULL_REFERENCE, instance, Value.NULL_GC, Value.I32(-1), Value.I32(-1), Value.I32(-1))
            assertTrap(TrapKind.ARRAY_OUT_OF_BOUNDS, instance, dest, Value.I32(2), Value.I32(0), Value.I32(1))
            assertTrap(sourceTrap, instance, dest, Value.I32(0), Value.I32(0), Value.I32(2))
            assertTrap(sourceTrap, instance, dest, Value.I32(0), Value.I32(-1), Value.I32(1))
            assertEquals(listOf(initial, initial), array.toList())
            instance.invokeFunction(0, listOf(dest, Value.I32(0), Value.I32(0), Value.I32(1)))
            if (op is ArrayInitData) assertEquals(Value.I32(0x04030201), array[0])
        }
    }

    private fun segmentInstance(op: Gc) = Instance(build {
        val storage = if (op is ArrayNewData || op is ArrayInitData) StorageType.Value(ValType.I32) else StorageType.Value(FuncRefType)
        types += ArrayType(FieldType(storage, Mutability.VAR))
        val array = RefType(HeapType.Index(0), nullable = true)
        val init = op is ArrayInitData || op is ArrayInitElem
        val params = if (init) listOf(array, ValType.I32, ValType.I32, ValType.I32) else listOf(ValType.I32, ValType.I32)
        types += FuncType(params, if (init) emptyList() else listOf(array))
        functions += Function(1, emptyList(), List(params.size) { LocalGet(it) } + op)
        dataCount = 1
        dataSegments += DataSegment(DataMode.Passive, byteArrayOf(1, 2, 3, 4))
        elementSegments += ElementSegment(0, null, ElementMode.Passive(FuncRefType), listOf(listOf(RefNull(HeapType.Func))))
    })

    private suspend fun assertTrap(expected: TrapKind, instance: Instance, vararg arguments: Value) {
        val trap = assertFailsWith<WasmTrap> { instance.invokeFunction(0, arguments.toList()) }
        assertEquals(expected, trap.kind)
    }

    private fun build(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure).build(ByteArray(0)).also(ModuleValidator::validate)
}

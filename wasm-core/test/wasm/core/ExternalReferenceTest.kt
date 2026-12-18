package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.ExternRefType
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class ExternalReferenceTest {
    private val anyRef = RefType(HeapType.Any, nullable = true)

    @Test
    fun guestAndHostIdentitiesSurviveConversionInEitherDirection(): Unit = runBlocking {
        val instance = Instance(ModuleBuilder().apply {
            types += StructType(emptyList())
            types += ArrayType(FieldType(StorageType.I8, Mutability.VAR))
            types += FuncType(listOf(anyRef), listOf(ExternRefType))
            types += FuncType(listOf(ExternRefType), listOf(anyRef))
            functions += Function(2, emptyList(), listOf(FcIndex(0x20, 0), Gc(27)))
            functions += Function(3, emptyList(), listOf(FcIndex(0x20, 0), Gc(26)))
        }.build(ByteArray(0)).also(ModuleValidator::validate))
        val interpreter = Interpreter()
        suspend fun convert(index: Int, ref: Value): Value =
            interpreter.invoke(instance, index, listOf(ref)).single()
        val struct = Value.Ref.Gc(StructObject(instance, 0, mutableListOf()))
        val array = Value.Ref.Gc(ArrayObject(instance, 1, mutableListOf()))
        for (ref in listOf(struct, array, Value.Ref.I31(-1), Value.Ref.I31(0))) {
            val external = convert(0, ref)
            assertIs<Value.Ref.Host>(external)
            assertEquals(external, convert(0, ref))
            val restored = convert(1, external)
            assertEquals(ref, restored)
            if (ref is Value.Ref.Gc) assertSame(ref.value, (restored as Value.Ref.Gc).value)
        }
        // Host values which happen to be guest objects must stay opaque.
        for (external in listOf(Value.Ref.Host(array), Value.Ref.Host(struct.value), Value.Ref.Extern(42))) {
            val internal = convert(1, external)
            assertIs<Value.Ref.AnyExtern>(internal)
            assertSame(external, convert(0, internal))
        }
        assertEquals(Value.NULL_EXTERN, convert(0, Value.NULL_GC))
        assertEquals(Value.NULL_GC, convert(1, Value.NULL_EXTERN))
        assertEquals(Value.NULL_GC, convert(1, Value.Ref.Host(null)))
    }

    @Test
    fun constantExpressionsUseTheSameConversions() {
        val instance = Instance(ModuleBuilder().apply {
            types += StructType(emptyList())
            globals += Global(GlobalType(ExternRefType, Mutability.CONST), listOf(Gc(1, 0), Gc(27)))
            globals += Global(GlobalType(anyRef, Mutability.CONST), listOf(FcIndex(0x23, 0), Gc(26)))
            globals += Global(GlobalType(anyRef, Mutability.CONST), listOf(I32Const(-7), Gc(28), Gc(27), Gc(26)))
        }.build(ByteArray(0)).also(ModuleValidator::validate))
        assertIs<Value.Ref.Host>(instance.globals[0].value)
        val struct = assertIs<Value.Ref.Gc>(instance.globals[1].value)
        val target = assertIs<StructObject>(struct.value)
        assertSame(instance.gcOwner, target.owner)
        assertEquals(Value.Ref.I31(-7), instance.globals[2].value)
    }
}

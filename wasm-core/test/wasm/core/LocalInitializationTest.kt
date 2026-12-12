package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class LocalInitializationTest {
    @Test
    fun vectorLocalHasFreshStorageOnEveryCall(): Unit = runBlocking {
        val module = ModuleBuilder().apply {
            types += FuncType(emptyList(), listOf(ValType.V128))
            functions += Function(
                0,
                List(15) { ValType.I32 } + ValType.V128,
                listOf(Instr.FcIndex(0x20, 15)),
            )
            exports += Export("run", ExportDesc.Function(0))
        }.build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
        ModuleValidator.validate(module, ModuleValidationLimits(allowInertV128Types = true))
        val instance = Instance(Store(), module, ResolvedImports())
        val first = instance.invoke("run").single() as Value.V128
        first.bytes.fill(42)
        val second = instance.invoke("run").single() as Value.V128
        assertContentEquals(ByteArray(16), second.bytes)
        assertContentEquals(ByteArray(16) { 42 }, first.bytes)
    }

    @Test
    fun borrowedSlotsAreZeroedAndDeclarationsStayDistinctAcrossInstances() {
        val module = ModuleBuilder().build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
        val locals = List(16) {
            when (it % 4) {
                0 -> ValType.I32
                1 -> ValType.F32
                2 -> ValType.I64
                else -> ValType.F64
            }
        }
        val stack = RuntimeValueStack(initialCapacity = 1)
        val argument = Value.Ref.Host(Any())
        stack.addLast(argument)
        repeat(3) {
            stack.appendZeroLocals(0, locals, module)
            assertSame(argument, stack[0])
            assertEquals(
                List(4) { listOf(Value.I32(0), Value.F32(0f), Value.I64(0L), Value.F64(0.0)) }.flatten(),
                stack.toList(1, 16),
            )
            for (index in 1..16) stack[index] = Value.I64(-1)
            stack.truncate(1)
            stack.appendZeroLocals(0, List(16) { ValType.F64 }, module)
            assertEquals(List(16) { Value.F64(0.0) }, stack.toList(1, 16))
            stack.truncate(1)
        }
    }
}

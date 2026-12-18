package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Table
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

class CallTransferTest {
    @Test
    fun aWideTableCallUsesItsOriginalIndexAndChargesExactlyOnce(): Unit = runBlocking {
        val signature = FuncType(emptyList(), listOf(ValType.I32))
        val module = ModuleBuilder().apply {
            types += signature
            imports += Import("host", "value", ImportDesc.Function(0))
            repeat(4096) { tables += Table(TableType(FuncRefType, Limits(0u, 0u))) }
            tables += Table(TableType(FuncRefType, Limits(1u, 1u)))
            for (tail in listOf(false, true)) {
                functions += Function(0, emptyList(), listOf(I32Const(0), CallIndirect(0, 4096, tail)))
            }
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            var calls = 0
            val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 4, instructionCosts = costs))
            val guest = Instance(store, module, ResolvedImports(functions = listOf(HostImport(signature) {
                calls++
                listOf(Value.I32(42))
            })))
            guest.tables.last().set(0, Value.Ref.Func(0, guest))
            for (index in 1..2) {
                assertEquals(listOf(Value.I32(42)), guest.invokeFunction(index))
                assertEquals(index, calls)
                assertEquals(4L - index * 2, store.fuel)
            }
            store.cancel()
        }
    }

    @Test
    fun replacingAPooledFrameReloadsCodeAndDropsOnlyTheTailCallersOperands(): Unit = runBlocking {
        for (transfer in listOf(
            listOf(Call(0, tail = true)),
            listOf(I64Const(0L), CallIndirect(0, 1, tail = true)),
            listOf(RefFunc(0), CallRef(0, tail = true)),
        )) {
            val module = forwardingModule(transfer)
            val fuel = 9L + transfer.size
            for (scalar in listOf(false, true)) {
                var forwardingFrame: GuestCallFrame? = null
                val calls = mutableListOf<Int>()
                val store = Store(StoreConfig(
                    limits = ExecutionLimits(maxFrames = 2, maxLocalStackSlots = 3, maxValueStackSlots = 4),
                    checkpointInterval = 2,
                    fuelEnabled = true,
                    initialFuel = fuel,
                    instructionCosts = if (scalar) InstructionCostTable { 1L } else null,
                    listener = object : ExecutionListener {
                        override fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {
                            calls += functionIndex
                            val frame = instance.store.stack.frames.last()
                            if (functionIndex == 1) forwardingFrame = frame
                            if (functionIndex == 0) {
                                assertSame(forwardingFrame, frame)
                                assertEquals(listOf(Value.I32(34)), arguments)
                                assertEquals(listOf(Value.I32(3)), instance.store.stack.values.toList())
                            }
                        }
                    },
                ))
                try {
                    val guest = Instance(store, module, ResolvedImports())
                    guest.tables[1].set(0, Value.Ref.Func(0, guest))
                    assertEquals(listOf(Value.I32(42)), guest.invoke("run", listOf(Value.I32(34))))
                    assertEquals(listOf(2, 1, 0), calls)
                    assertEquals(0L, store.fuel)
                } finally {
                    store.cancel()
                }
            }
        }
    }

    private fun forwardingModule(transfer: List<Instr>): Module = ModuleBuilder().apply {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        tables += Table(TableType(FuncRefType, Limits(0u, 0u)))
        tables += Table(TableType(FuncRefType, Limits(1uL, 1uL, indexType = IndexType.I64)))
        functions += Function(0, listOf(ValType.F64), listOf(LocalGet(0), I32Const(5), Numeric(0x6A)))
        functions += Function(
            0, listOf(ValType.F32),
            listOf(I64Const(-1L), LocalGet(0)) + transfer + Unreachable,
        )
        functions += Function(0, emptyList(), listOf(I32Const(3), LocalGet(0), Call(1), Numeric(0x6A)))
        exports += Export("leaf", ExportDesc.Function(0))
        exports += Export("run", ExportDesc.Function(2))
    }.build(ByteArray(0)).also(ModuleValidator::validate)
}

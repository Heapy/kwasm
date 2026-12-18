package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.F32Const
import io.heapy.kwasm.binary.Instr.FcIndex
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.Load
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.Fusion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class PlannedTrapAttributionTest {
    @Test
    fun aFaultChargesTheFusedPrefixThroughTheFaultingInstruction(): Unit = runBlocking {
        suspend fun check(module: Module, pc: Int, address: Int? = null) {
            for (costs in listOf(InstructionCostTable { 1L }, null)) {
                var fuelAtTrap = -1L
                val store = Store(StoreConfig(
                    initialFuel = 100,
                    fuelEnabled = true,
                    instructionCosts = costs,
                    listener = object : ExecutionListener {
                        override fun onTrap(instance: Instance, trap: WasmTrap) {
                            fuelAtTrap = instance.store.fuel
                        }
                    },
                ))
                val instance = Instance(store, module, ResolvedImports())
                val args = if (address != null) {
                    instance.memories.single().storeI32(0, 65_536)
                    listOf(Value.I32(address))
                } else emptyList()
                val trap = assertFailsWith<ExecutionTrap> { instance.invoke("run", args) }
                assertEquals(pc, trap.guestStack.single().instructionIndex)
                assertEquals(100L - pc - 1, fuelAtTrap, "fuel at pc $pc, custom costs = ${costs != null}")
                assertEquals(fuelAtTrap, store.fuel)
            }
        }
        check(plannedDivisionTrapModule(trapInSecondOperation = false), 2)
        check(plannedDivisionTrapModule(trapInSecondOperation = true), 4)
        check(plannedNestedLoadTrapModule(), 1, 65_536)
        check(plannedNestedLoadTrapModule(), 2, 0)
    }

    @Test
    fun plannedFusionPublishesExactTrapPcAcrossDispatchAndCheckpointModes(): Unit = runBlocking {
        assertExactTrapPcAcrossModes(
            module = plannedDivisionTrapModule(trapInSecondOperation = false),
            expectedKind = TrapKind.INTEGER_DIVIDE_BY_ZERO,
            expectedPc = 2,
            expectedPlan = expectedTwoSlotPlan,
        )
        assertExactTrapPcAcrossModes(
            module = plannedDivisionTrapModule(trapInSecondOperation = true),
            expectedKind = TrapKind.INTEGER_DIVIDE_BY_ZERO,
            expectedPc = 4,
            expectedPlan = expectedTwoSlotPlan,
        )
        val memoryModule = plannedNestedLoadTrapModule()
        assertExactTrapPcAcrossModes(
            module = memoryModule,
            expectedKind = TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS,
            expectedPc = 1,
            arguments = listOf(Value.I32(65_536)),
            expectedPlan = Fusion.encode(Fusion.LOAD, 3),
        )
        assertExactTrapPcAcrossModes(
            module = memoryModule,
            expectedKind = TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS,
            expectedPc = 2,
            arguments = listOf(Value.I32(0)),
            initialMemoryWord = 65_536,
            expectedPlan = Fusion.encode(Fusion.LOAD, 3),
        )
        assertExactTrapPcAcrossModes(
            module = trappingConversionModule(),
            expectedKind = TrapKind.INVALID_CONVERSION_TO_INTEGER,
            expectedPc = 1,
        )
    }

    @Test
    fun everyTrappingBinaryPlanPublishesItsExactOperationPc(): Unit = runBlocking {
        for (case in forcedPlannedDivisionCases()) {
            val module = forcedPlannedDivisionModule(case)
            for (mode in CheckpointMode.entries) {
                val store = Store(StoreConfig(checkpointMode = mode))
                val body = module.functions.single().body
                val plan = checkNotNull(store.code.planFor(body).fusions)
                plan.fill(0)
                plan[case.planPc] = case.plan

                val trap = assertFailsWith<ExecutionTrap>("${case.name} in $mode") {
                    Instance(store, module, ResolvedImports()).invoke("run")
                }
                assertEquals(
                    TrapKind.INTEGER_DIVIDE_BY_ZERO,
                    trap.kind,
                    "${case.name} in $mode",
                )
                assertEquals(
                    case.trapPc,
                    trap.guestStack.single().instructionIndex,
                    "${case.name} in $mode",
                )
            }
        }
    }

    private suspend fun assertExactTrapPcAcrossModes(
        module: Module,
        expectedKind: TrapKind,
        expectedPc: Int,
        arguments: List<Value> = emptyList(),
        initialMemoryWord: Int? = null,
        expectedPlan: Byte? = null,
    ) {
        val instances = CheckpointMode.entries.map { mode ->
            val store = Store(StoreConfig(checkpointMode = mode))
            if (expectedPlan != null) {
                assertEquals(
                    expectedPlan,
                    store.code.planFor(module.functions.single().body).fusions!!.first(),
                    mode.toString(),
                )
            }
            Instance(
                store,
                module,
                ResolvedImports(),
            )
        }
        val traps = instances.map { candidate ->
            if (initialMemoryWord != null) {
                val bytes = candidate.memories.single().borrowBytes()
                bytes[0] = initialMemoryWord.toByte()
                bytes[1] = (initialMemoryWord ushr 8).toByte()
                bytes[2] = (initialMemoryWord ushr 16).toByte()
                bytes[3] = (initialMemoryWord ushr 24).toByte()
            }
            assertFailsWith<ExecutionTrap> { candidate.invoke("run", arguments) }
        }
        val expected = traps.first()
        assertEquals(expectedKind, expected.kind)
        assertEquals(expectedPc, expected.guestStack.single().instructionIndex)
        traps.drop(1).forEach { trap ->
            assertEquals(expected.kind, trap.kind)
            assertEquals(expected.message, trap.message)
            assertEquals(expected.functionIndex, trap.functionIndex)
            assertEquals(expected.functionName, trap.functionName)
            assertEquals(expected.guestStack, trap.guestStack)
        }
    }

    private fun forcedPlannedDivisionModule(case: ForcedPlannedDivision): Module =
        validatedModule {
            types += FuncType(emptyList(), case.results)
            functions += Function(0, listOf(ValType.I32), case.body)
            exports += Export("run", ExportDesc.Function(0))
        }

    private fun forcedPlannedDivisionCases(): List<ForcedPlannedDivision> = buildList {
        add(
            ForcedPlannedDivision(
                name = "STACK_BINARY_SET",
                plan = Fusion.encode(Fusion.STACK_SET, 2),
                planPc = 2,
                trapPc = 2,
                results = emptyList(),
                body = listOf(
                    I32Const(1),
                    I32Const(0),
                    Numeric(0x6D),
                    FcIndex(0x21, 0),
                ),
            ),
        )
        addAll(
            pairedForcedPlans(
                name = "CONST_BINARY",
                plan = Fusion.encode(Fusion.OPERAND, 2),
                setPlan = Fusion.encode(Fusion.OPERAND, 3),
                planPc = 1,
                trapPc = 2,
                body = listOf(I32Const(1), I32Const(0), Numeric(0x6D)),
            ),
        )
        add(
            ForcedPlannedDivision(
                name = "PRODUCERS_BINARY_SET_BR",
                plan = Fusion.encode(Fusion.UPDATE_BRANCH, 5),
                planPc = 0,
                trapPc = 2,
                results = emptyList(),
                body = listOf(
                    FcIndex(0x20, 0),
                    I32Const(0),
                    Numeric(0x6D),
                    FcIndex(0x21, 0),
                    Br(0),
                ),
            ),
        )
        addAll(
            pairedForcedPlans(
                name = "LOCAL_BINARY",
                plan = Fusion.encode(Fusion.OPERAND, 2),
                setPlan = Fusion.encode(Fusion.OPERAND, 3),
                planPc = 1,
                trapPc = 2,
                body = listOf(I32Const(1), FcIndex(0x20, 0), Numeric(0x6D)),
            ),
        )
        addAll(
            pairedForcedPlans(
                name = "PRODUCERS_BINARY",
                plan = Fusion.encode(Fusion.PAIR, 3),
                setPlan = Fusion.encode(Fusion.PAIR_SET, 4),
                planPc = 0,
                trapPc = 2,
                body = listOf(FcIndex(0x20, 0), I32Const(0), Numeric(0x6D)),
            ),
        )
        addAll(
            pairedForcedPlans(
                name = "PRODUCERS_BINARY_BINARY",
                plan = Fusion.encode(Fusion.PAIR, 4),
                setPlan = Fusion.encode(Fusion.PAIR_SET, 5),
                planPc = 1,
                trapPc = 4,
                body = listOf(
                    I32Const(5),
                    FcIndex(0x20, 0),
                    I32Const(0),
                    Numeric(0x6A),
                    Numeric(0x6D),
                ),
            ),
        )
        addAll(
            pairedForcedPlans(
                name = "PRODUCERS_BINARY_BINARY_BINARY",
                plan = Fusion.encode(Fusion.PAIR, 5),
                setPlan = Fusion.encode(Fusion.PAIR_SET, 6),
                planPc = 2,
                trapPc = 6,
                body = listOf(
                    I32Const(7),
                    I32Const(0),
                    FcIndex(0x20, 0),
                    I32Const(1),
                    Numeric(0x6A),
                    Numeric(0x6C),
                    Numeric(0x6D),
                ),
            ),
        )
    }

    private fun pairedForcedPlans(
        name: String,
        plan: Byte,
        setPlan: Byte,
        planPc: Int,
        trapPc: Int,
        body: List<Instr>,
    ): List<ForcedPlannedDivision> = listOf(
        ForcedPlannedDivision(
            name = name,
            plan = plan,
            planPc = planPc,
            trapPc = trapPc,
            results = listOf(ValType.I32),
            body = body,
        ),
        ForcedPlannedDivision(
            name = "${name}_SET",
            plan = setPlan,
            planPc = planPc,
            trapPc = trapPc,
            results = emptyList(),
            body = body + FcIndex(0x21, 0),
        ),
    )

    private fun plannedDivisionTrapModule(trapInSecondOperation: Boolean): Module =
        validatedModule {
            types += FuncType(emptyList(), emptyList())
            functions += Function(
                0,
                listOf(ValType.I32),
                if (trapInSecondOperation) {
                    listOf(
                        FcIndex(0x20, 0),
                        I32Const(2),
                        Numeric(0x6D),
                        I32Const(0),
                        Numeric(0x6D),
                        FcIndex(0x21, 0),
                    )
                } else {
                    listOf(
                        FcIndex(0x20, 0),
                        I32Const(0),
                        Numeric(0x6D),
                        I32Const(1),
                        Numeric(0x6A),
                        FcIndex(0x21, 0),
                    )
                },
            )
            exports += Export("run", ExportDesc.Function(0))
        }

    private fun plannedNestedLoadTrapModule(): Module = validatedModule {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        memories += Memory(MemoryType(Limits(1u, 1u)))
        functions += Function(
            0,
            emptyList(),
            listOf(
                FcIndex(0x20, 0),
                Load(0x28, align = 2, offset = 0uL),
                Load(0x28, align = 2, offset = 0uL),
            ),
        )
        exports += Export("run", ExportDesc.Function(0))
    }

    private fun trappingConversionModule(): Module = validatedModule {
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(0, emptyList(), listOf(F32Const(Float.NaN), Numeric(0xA8)))
        exports += Export("run", ExportDesc.Function(0))
    }

    private fun validatedModule(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure).build(WASM_HEADER).also(ModuleValidator::validate)

    private data class ForcedPlannedDivision(
        val name: String,
        val plan: Byte,
        val planPc: Int,
        val trapPc: Int,
        val results: List<ValType>,
        val body: List<Instr>,
    )

    private companion object {
        val expectedTwoSlotPlan: Byte =
            if (USE_TWO_SLOT_I32_EXPRESSION_PLAN) {
                Fusion.encode(Fusion.TWO_SLOT, 6)
            } else {
                Fusion.encode(Fusion.EXPRESSION, 6)
            }

        val WASM_HEADER: ByteArray =
            byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
    }
}

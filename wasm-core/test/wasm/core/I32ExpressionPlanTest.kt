package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.Fusion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class I32ExpressionPlanTest {
    @Test
    fun twoSlotPlanMatchesScalarCheckpointState(): Unit = runBlocking {
        val module = expressionModule()
        val body = module.functions[0].body
        assertEquals(
            expectedTwoSlotPlan,
            Store().code.planFor(body).fusions!![2],
        )

        for (interval in listOf(1, 6, 7, 17)) {
            assertEquals(
                invokeWithTrace(module, interval, fused = false),
                invokeWithTrace(module, interval, fused = true),
                "checkpoint interval $interval",
            )
        }
        assertEquals(
            42,
            invoke(
                module,
                StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent),
            ),
        )
    }

    @Test
    fun depthThreeExpressionKeepsTheExistingScratchPlan(): Unit = runBlocking {
        val module = expressionModule()
        val body = module.functions[1].body

        assertEquals(
            Fusion.encode(Fusion.EXPRESSION, 6),
            Store().code.planFor(body).fusions!![2],
        )
        for (mode in CheckpointMode.entries) {
            assertEquals(42, invoke(module, StoreConfig(checkpointMode = mode), "depth3"))
        }
    }

    private suspend fun invokeWithTrace(
        module: Module,
        checkpointInterval: Int,
        fused: Boolean,
    ): ExecutionTrace {
        val checkpoints = mutableListOf<Pair<Int?, Int?>>()
        val store = Store(
            StoreConfig(
                checkpointInterval = checkpointInterval,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        checkpoints += functionIndex to instructionIndex
                    }
                },
            ),
        )
        if (!fused) store.code.planFor(module.functions[0].body).fusions!!.fill(0)
        return ExecutionTrace(invoke(module, store = store), checkpoints)
    }

    private suspend fun invoke(
        module: Module,
        config: StoreConfig = StoreConfig(),
        export: String = "depth2",
    ): Int = invoke(module, Store(config), export)

    private suspend fun invoke(
        module: Module,
        store: Store,
        export: String = "depth2",
    ): Int = (
        Instance(store, module, ResolvedImports()).invoke(export).single() as Value.I32
    ).v

    private fun expressionModule(): Module = validatedModule {
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(
            typeIndex = 0,
            locals = listOf(ValType.I32),
            body = listOf(
                I32Const(20),
                LocalSet(0),
                LocalGet(0),
                I32Const(6),
                Numeric(0x6B),
                I32Const(3),
                Numeric(0x6C),
                LocalSet(0),
                LocalGet(0),
            ),
        )
        functions += Function(
            typeIndex = 0,
            locals = listOf(ValType.I32),
            body = listOf(
                I32Const(20),
                LocalSet(0),
                LocalGet(0),
                I32Const(6),
                I32Const(16),
                Numeric(0x6A),
                Numeric(0x6A),
                LocalSet(0),
                LocalGet(0),
            ),
        )
        exports += Export("depth2", ExportDesc.Function(0))
        exports += Export("depth3", ExportDesc.Function(1))
    }

    private fun validatedModule(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure).build(WASM_HEADER).also(ModuleValidator::validate)

    private data class ExecutionTrace(
        val result: Int,
        val checkpoints: List<Pair<Int?, Int?>>,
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

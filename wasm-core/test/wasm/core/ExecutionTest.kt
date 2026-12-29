package io.heapy.kwasm

import io.heapy.kwasm.binary.AnyRefType
import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.DataMode
import io.heapy.kwasm.binary.DataSegment
import io.heapy.kwasm.binary.ElementMode
import io.heapy.kwasm.binary.ElementSegment
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.Table
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class ExecutionTest {
    @Test
    fun duplicateDefinitionLeavesExistingHostFunctionCallable(): Unit = runBlocking {
        val type = FuncType(emptyList(), listOf(ValType.I32))
        val linker = Linker().defineFunction("host", "function", type) { listOf(Value.I32(7)) }
        val failure = assertFailsWith<LinkException> {
            linker.defineFunction("host", "function", type) { listOf(Value.I32(42)) }
        }
        assertEquals("host", failure.importModule)
        assertEquals("function", failure.importName)
        assertEquals(listOf(Value.I32(7)), linker.instantiate(importedFunctionModule(type)).invoke("host"))
    }

    @Test
    fun instanceRegistrationIsAtomicWhenALaterExportConflicts(): Unit = runBlocking {
        val type = FuncType(emptyList(), listOf(ValType.I32))
        val store = Store()
        val guest = validatedModule {
            types += type
            functions += Function(0, emptyList(), listOf(I32Const(42)))
            exports += Export("first", ExportDesc.Function(0))
            exports += Export("function", ExportDesc.Function(0))
        }
        val linker = Linker().defineFunction("host", "function", type) { listOf(Value.I32(7)) }
        val failure = assertFailsWith<LinkException> {
            linker.defineInstance("host", Instance(store, guest, ResolvedImports()))
        }
        assertEquals("host", failure.importModule)
        assertEquals("function", failure.importName)
        // The earlier export can still be defined and the existing definition is unchanged.
        linker.defineFunction("host", "first", type) { listOf(Value.I32(3)) }
        val consumer = linker.instantiate(importedFunctionModule(type), store)
        assertEquals(listOf(Value.I32(7)), consumer.invoke("host"))
    }

    @Test
    fun zeroAndFailedGrowthKeepTheLiveMemoryView() {
        val memory = MemoryInstance(MemoryType(Limits(1u, 2u)))
        val view = memory.borrowBytes()
        view[0] = 42
        assertEquals(1, memory.grow(0))
        assertSame(view, memory.borrowBytes())
        assertEquals(-1, memory.grow(-1))
        assertEquals(-1, memory.grow(2))
        assertSame(view, memory.borrowBytes())
        assertEquals(1, memory.grow(1))
        assertEquals(42, memory.loadByte(0))
        assertEquals(0, memory.loadByte(MemoryType.DEFAULT_PAGE_SIZE.toLong()))
        assertEquals(2, memory.grow(0))
    }

    @Test
    fun guestRecursionUsesConfiguredHeapFrames(): Unit = runBlocking {
        val instance = Instance(recursiveCountdownModule(tail = false))

        assertEquals(
            listOf(Value.I32(0)),
            withTimeout(30_000) {
                instance.invoke("countdown", listOf(Value.I32(10_000)))
            },
        )
    }

    @Test
    fun linkedGuestImportAliasesResolveWithoutUsingTheHostStack(): Unit = runBlocking {
        val type = FuncType(emptyList(), listOf(ValType.I32))
        val baseModule = validatedModule {
            types += type
            functions += Function(0, emptyList(), listOf(I32Const(42)))
            exports += Export("value", ExportDesc.Function(0))
        }
        val aliasModule = validatedModule {
            types += type
            imports += Import("chain", "value", ImportDesc.Function(0))
            exports += Export("value", ExportDesc.Function(0))
        }
        val store = Store()
        var target = Instance(store, baseModule, ResolvedImports())
        repeat(5_000) {
            val address = target.functionAddress(0)
            target = Instance(store, aliasModule, ResolvedImports(functions = listOf(address)))
            assertTrue(address === target.functionAddress(0))
        }

        assertEquals(listOf(Value.I32(42)), target.invoke("value"))
    }

    @Test
    fun linkedFunctionsCompareRecursiveTypesAcrossModuleIndexSpaces(): Unit = runBlocking {
        val nullableStructAt0 = RefType(HeapType.Index(0), nullable = true)
        val importer = validatedModule {
            types += StructType(emptyList())
            types += FuncType(listOf(nullableStructAt0), listOf(ValType.I32))
            imports += Import("typed", "value", ImportDesc.Function(1))
            exports += Export("value", ExportDesc.Function(0))
        }
        val target = validatedModule {
            // Shift the equivalent struct/function shapes to different indices.
            types += FuncType(emptyList(), emptyList())
            types += StructType(emptyList())
            types += FuncType(
                listOf(RefType(HeapType.Index(1), nullable = true)),
                listOf(ValType.I32),
            )
            functions += Function(2, emptyList(), listOf(I32Const(42)))
            exports += Export("value", ExportDesc.Function(0))
        }
        val store = Store()
        val targetInstance = Instance(store, target, ResolvedImports())
        val importedInstance = Linker()
            .defineInstance("typed", targetInstance)
            .instantiate(importer, store)

        assertEquals(
            listOf(Value.I32(42)),
            importedInstance.invoke("value", listOf(Value.NULL_GC)),
        )
        assertEquals(
            listOf(Value.I32(42)),
            importedInstance.invoke(
                "value",
                listOf(
                    Value.Ref.Gc(
                        importedInstance.newStruct(0, defaults = true),
                    ),
                ),
            ),
        )
    }

    @Test
    fun frameLimitProducesCallStackExhaustionTrap(): Unit = runBlocking {
        val store = Store(StoreConfig(limits = ExecutionLimits(maxFrames = 16)))
        val instance = Instance(store, recursiveCountdownModule(tail = false), ResolvedImports())

        val trap = assertFailsWith<ExecutionTrap> {
            instance.invoke("countdown", listOf(Value.I32(100)))
        }
        assertEquals(TrapKind.CALL_STACK_EXHAUSTED, trap.kind)
        assertTrue(trap.guestStack.isNotEmpty())
    }

    @Test
    fun tailCallsReplaceTheCurrentFrame(): Unit = runBlocking {
        val store = Store(StoreConfig(limits = ExecutionLimits(maxFrames = 1)))
        val instance = Instance(store, recursiveCountdownModule(tail = true), ResolvedImports())

        assertEquals(
            listOf(Value.I32(0)),
            instance.invoke("countdown", listOf(Value.I32(10_000))),
        )
    }

    @Test
    fun wideHostCallsKeepArgumentOrderAndTheCorrectStackPrefix(): Unit = runBlocking {
        val width = 4096
        val type = FuncType(List(width) { ValType.I32 }, listOf(ValType.I32))
        val host = HostImport(type) { arguments ->
            assertEquals(width, arguments.size)
            for (index in arguments.indices) {
                assertEquals(Value.I32(index - 7), arguments[index])
            }
            listOf(Value.I32(17))
        }
        for (tail in listOf(false, true)) {
            val module = validatedModule {
                types += type
                types += FuncType(emptyList(), listOf(ValType.I32))
                imports += Import("m", "host", ImportDesc.Function(0))
                val body = buildList {
                    add(I32Const(25))
                    repeat(width) { add(I32Const(it - 7)) }
                    if (tail) {
                        add(Call(0, tail = true))
                    } else {
                        add(Call(0))
                        add(Numeric(0x6a))
                    }
                }
                functions += Function(1, emptyList(), body)
                exports += Export("wide", ExportDesc.Function(1))
            }
            val guest = Instance(Store(), module, ResolvedImports(functions = listOf(host)))
            repeat(2) {
                assertEquals(listOf(Value.I32(if (tail) 17 else 42)), guest.invoke("wide"))
                assertEquals(0, guest.store.stack.values.size)
            }
        }
    }

    @Test
    fun suspendHostImportParksWithoutBlockingAndResumes(): Unit = runBlocking {
        val release = CompletableDeferred<Int>()
        val module = importedFunctionModule(FuncType(emptyList(), listOf(ValType.I32)))
        val store = Store()
        val instance = Instance(
            store,
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), listOf(ValType.I32))) {
                        listOf(Value.I32(release.await()))
                    },
                ),
            ),
        )

        val invocation = async { instance.invoke("host") }
        store.status.first { it == StoreStatus.InHostImport }
        assertFalse(invocation.isCompleted)

        release.complete(42)
        assertEquals(listOf(Value.I32(42)), invocation.await())
        assertEquals(StoreStatus.Idle, store.status.value)
    }

    @Test
    fun snapshotCaptureRejectsAHostImportThatHasNotActuallySuspended(): Unit = runBlocking {
        val type = FuncType(emptyList(), emptyList())
        val module = importedFunctionModule(type)
        val store = Store()
        lateinit var instance: Instance
        var captureFailure: SnapshotStateException? = null
        instance = Instance(
            store,
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(type) {
                        captureFailure = assertFailsWith<SnapshotStateException> {
                            store.captureSnapshotState(instance)
                        }
                        emptyList()
                    },
                ),
            ),
        )

        assertEquals(emptyList(), instance.invoke("host"))
        assertTrue(
            captureFailure?.message.orEmpty().contains("has not parked"),
            captureFailure?.message,
        )
        assertEquals(StoreStatus.Idle, store.status.value)
    }

    @Test
    fun cancellationPoisonsStoreAndFutureCallsFailFast(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            functions += Function(
                typeIndex = 0,
                locals = emptyList(),
                body = listOf(Loop(BlockType.Empty, listOf(Br(0)))),
            )
            exports += Export("spin", ExportDesc.Function(0))
        }
        val store = Store(StoreConfig(checkpointInterval = 1))
        val instance = Instance(store, module, ResolvedImports())

        assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> {
            withTimeout(50) { instance.invoke("spin") }
        }
        assertTrue(store.poisoned)
        assertEquals(StoreStatus.Poisoned, store.status.value)
        assertFailsWith<PoisonedStoreException> { instance.invoke("spin") }
    }

    @Test
    fun fuelCanTrapOrSuspendUntilTheWholeInstructionCostIsAvailable(): Unit = runBlocking {
        val module = constantModule()
        val trappingStore = Store(
            StoreConfig(
                fuelEnabled = true,
                initialFuel = 0,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Trap,
            ),
        )
        val trappingInstance = Instance(trappingStore, module, ResolvedImports())
        assertEquals(
            TrapKind.OUT_OF_FUEL,
            assertFailsWith<OutOfFuel> { trappingInstance.invoke("value") }.kind,
        )

        val suspendingStore = Store(
            StoreConfig(
                fuelEnabled = true,
                initialFuel = 0,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
                instructionCosts = InstructionCostTable { 2L },
            ),
        )
        val suspendingInstance = Instance(suspendingStore, module, ResolvedImports())
        val invocation = async { suspendingInstance.invoke("value") }
        suspendingStore.status.first { it == StoreStatus.WaitingForFuel }

        suspendingStore.addFuel(1)
        assertEquals(null, withTimeoutOrNull(25) { invocation.await() })
        suspendingStore.addFuel(1)
        assertEquals(listOf(Value.I32(7)), invocation.await())
        assertEquals(0, suspendingStore.fuel)
    }

    @Test
    fun disabledFuelSelectsTheUnmeteredLoopOnce(): Unit = runBlocking {
        var costLookups = 0
        val store = Store(
            StoreConfig(
                fuelEnabled = false,
                instructionCosts = InstructionCostTable {
                    costLookups++
                    100L
                },
            ),
        )

        assertEquals(
            listOf(Value.I32(7)),
            Instance(store, constantModule(), ResolvedImports()).invoke("value"),
        )
        assertEquals(0, costLookups)
        assertEquals(0, store.fuel)
    }

    @Test
    fun compiledOutEquivalentUsesTheCheckpointFreeControlLoop(): Unit = runBlocking {
        var checkpoints = 0
        val store = Store(
            StoreConfig(
                checkpointInterval = 1,
                checkpointMode = CheckpointMode.CompiledOutEquivalent,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        checkpoints += 1
                    }
                },
            ),
        )

        assertEquals(
            listOf(Value.I32(7)),
            Instance(store, constantModule(), ResolvedImports()).invoke("value"),
        )
        assertEquals(0, checkpoints)
        assertEquals(StoreStatus.Idle, store.status.value)
    }

    @Test
    fun compiledOutEquivalentCannotBeCombinedWithFuel() {
        assertFailsWith<IllegalArgumentException> {
            StoreConfig(
                checkpointMode = CheckpointMode.CompiledOutEquivalent,
                fuelEnabled = true,
            )
        }
    }

    @Test
    fun explicitPauseIsObservedBeforeTheFirstGuestInstruction(): Unit = runBlocking {
        val store = Store()
        val instance = Instance(store, constantModule(), ResolvedImports())
        val pause = store.requestPause()
        val invocation = async { instance.invoke("value") }

        pause.awaitPaused()
        assertEquals(StoreStatus.Paused, store.status.value)
        assertFalse(invocation.isCompleted)
        pause.resume()

        assertEquals(listOf(Value.I32(7)), invocation.await())
    }

    @Test
    fun pauseFastFlagRemainsSetUntilTheNewestGenerationResumes() {
        val store = Store()
        val first = store.requestPause()
        val second = store.requestPause()

        first.resume()
        assertTrue(store.controller.pausePending)

        second.resume()
        assertFalse(store.controller.pausePending)
    }

    @Test
    fun hostExceptionsRemainHostExceptionsAndDoNotPoisonTheStore(): Unit = runBlocking {
        val module = importedFunctionModule(FuncType(emptyList(), emptyList()))
        val store = Store()
        val instance = Instance(
            store,
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) {
                        throw IllegalStateException("host failure")
                    },
                ),
            ),
        )

        assertEquals(
            "host failure",
            assertFailsWith<IllegalStateException> { instance.invoke("host") }.message,
        )
        assertFalse(store.poisoned)
        assertEquals(StoreStatus.Idle, store.status.value)
    }

    @Test
    fun extendedConstantsObserveTheOperandLimitAcrossInitializers() {
        val module = validatedModule {
            globals += Global(
                GlobalType(ValType.I32, Mutability.CONST),
                listOf(I32Const(Int.MAX_VALUE), I32Const(1), Numeric(0x6A)),
            )
            globals += Global(
                GlobalType(ValType.I64, Mutability.CONST),
                listOf(I64Const(6), I64Const(9), I64Const(2), Numeric(0x7D), Numeric(0x7E)),
            )
            globals += Global(
                GlobalType(ValType.I32, Mutability.CONST),
                listOf(GlobalGet(0), I32Const(1), Numeric(0x6B)),
            )
        }
        fun store(slots: Int) = Store(StoreConfig(limits = ExecutionLimits(maxValueStackSlots = slots)))
        val tight = store(2)
        val failure = assertFailsWith<InstantiationFailure> {
            Instance(tight, module, ResolvedImports())
        }
        assertEquals(TrapKind.STACK_EXHAUSTED, assertIs<WasmTrap>(failure.cause).kind)
        assertTrue(tight.stack.values.isEmpty())
        val exact = store(3)
        val globals = Instance(exact, module, ResolvedImports()).globals
        assertEquals(Value.I32(Int.MIN_VALUE), globals[0].value)
        assertEquals(Value.I64(42), globals[1].value)
        assertEquals(Value.I32(Int.MAX_VALUE), globals[2].value)
        assertTrue(exact.stack.values.isEmpty())
    }

    @Test
    fun constantExpressionsPreserveFloatBitsInHeapObjects() {
        val f32 = 0xffc1_2345u.toInt()
        val f64 = 0xfff8_0000_0000_1234uL.toLong()
        val module = validatedModule {
            types += StructType(
                listOf(
                    FieldType(StorageType.Value(ValType.F32), Mutability.CONST),
                    FieldType(StorageType.Value(ValType.F64), Mutability.CONST),
                ),
            )
            types += ArrayType(FieldType(StorageType.Value(ValType.F32), Mutability.CONST))
            globals += Global(
                GlobalType(RefType(HeapType.Index(0), nullable = false), Mutability.CONST),
                listOf(
                    F32Const(Float.fromBits(f32)),
                    F64Const(Double.fromBits(f64)),
                    StructNew(0),
                ),
            )
            globals += Global(
                GlobalType(RefType(HeapType.Index(1), nullable = false), Mutability.CONST),
                listOf(F32Const(Float.fromBits(f32)), I32Const(2), ArrayNew(1)),
            )
        }
        for (deterministic in listOf(false, true)) {
            val store = Store(StoreConfig(canonicalizeNaNs = deterministic))
            val globals = Instance(store, module, ResolvedImports()).globals
            val struct = assertIs<StructObject>(assertIs<Value.Ref.Gc>(globals[0].value).value)
            val array = assertIs<ArrayObject>(assertIs<Value.Ref.Gc>(globals[1].value).value)
            assertEquals(f32, assertIs<Value.F32>(struct[0]).v.toRawBits())
            assertEquals(f64, assertIs<Value.F64>(struct[1]).v.toRawBits())
            for (element in array.toList()) {
                assertEquals(f32, assertIs<Value.F32>(element).v.toRawBits())
            }
        }
    }

    @Test
    fun reinterpretPreservesNaNPayloadsInEachInterpreterLoop(): Unit = runBlocking {
        val f32 = 0xffc1_2345u.toInt()
        val f64 = 0xfff8_0000_0000_1234uL.toLong()
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32, ValType.I64))
            functions += Function(
                0,
                emptyList(),
                listOf(
                    F32Const(Float.fromBits(f32)), Numeric(0xBC),
                    F64Const(Double.fromBits(f64)), Numeric(0xBD),
                ),
            )
            exports += Export("bits", ExportDesc.Function(0))
        }
        for (config in listOf(
            StoreConfig(),
            StoreConfig(canonicalizeNaNs = true),
            StoreConfig(canonicalizeNaNs = true, checkpointMode = CheckpointMode.CompiledOutEquivalent),
            StoreConfig(canonicalizeNaNs = true, instructionCosts = InstructionCostTable { 1L }),
        )) {
            val instance = Instance(Store(config), module, ResolvedImports())
            val result = instance.invoke("bits")
            val expected = listOf(Value.I32(f32), Value.I64(f64))
            assertEquals(expected, result)
        }
    }

    @Test
    fun deterministicModeCanonicalizesNaNResults(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.F32))
            functions += Function(0, emptyList(), listOf(F32Const(Float.fromBits(0x7FA12345)), Numeric(0x91)))
            exports += Export("nan", ExportDesc.Function(0))
        }
        val store = Store(StoreConfig(canonicalizeNaNs = true))
        val result = Instance(store, module, ResolvedImports()).invoke("nan").single()

        assertIs<Value.F32>(result)
        assertEquals(0x7FC00000, result.v.toRawBits())
    }

    @Test
    fun deterministicModePreservesNaNConstantExpressions() {
        val module = validatedModule {
            globals += Global(
                GlobalType(ValType.F32, Mutability.CONST),
                listOf(F32Const(Float.fromBits(0x7FA12345))),
            )
        }
        val store = Store(StoreConfig(canonicalizeNaNs = true))

        val result = Instance(store, module, ResolvedImports()).globals.single().value

        assertIs<Value.F32>(result)
        assertEquals(0x7FA12345, result.v.toRawBits())
    }

    @Test
    fun floatingAbsClearsOnlyTheSignBitOfNanPayloads(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(listOf(ValType.F32), listOf(ValType.F32))
            types += FuncType(listOf(ValType.F64), listOf(ValType.F64))
            functions += Function(0, emptyList(), listOf(LocalGet(0), Numeric(0x8B)))
            functions += Function(1, emptyList(), listOf(LocalGet(0), Numeric(0x99)))
            exports += Export("abs32", ExportDesc.Function(0))
            exports += Export("abs64", ExportDesc.Function(1))
        }
        val instance = Instance(module)
        val f32 = assertIs<Value.F32>(
            instance.invoke("abs32", listOf(Value.F32(Float.fromBits(0xFFC0F1E2u.toInt())))).single(),
        )
        val f64 = assertIs<Value.F64>(
            instance.invoke(
                "abs64",
                listOf(Value.F64(Double.fromBits(0xFFF80000F1E27A6BuL.toLong()))),
            ).single(),
        )

        assertEquals(0x7FC0F1E2, f32.v.toRawBits())
        assertEquals(0x7FF80000F1E27A6BL, f64.v.toRawBits())
    }

    @Test
    fun numericOperationsReportTheSameTrapOnEveryDispatchPath(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            functions += Function(0, emptyList(), listOf(I32Const(8), I32Const(0), Numeric(0x6d)))
            exports += Export("div", ExportDesc.Function(0))
        }
        val traps = dispatchConfigs().map { config ->
            val guest = Instance(Store(config), module, ResolvedImports())
            assertFailsWith<ExecutionTrap> { guest.invoke("div") }
        }
        for (trap in traps) {
            assertEquals(TrapKind.INTEGER_DIVIDE_BY_ZERO, trap.kind)
            assertEquals(2, trap.guestStack.single().instructionIndex)
            assertEquals(traps.first().guestStack, trap.guestStack)
        }
    }

    @Test
    fun droppingASegmentTwiceKeepsItsEmptyStorageAndOtherSegmentsIntact(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            memories += Memory(MemoryType(Limits(1u, 1u)))
            dataSegments += DataSegment(DataMode.Passive, byteArrayOf(7))
            dataSegments += DataSegment(DataMode.Passive, byteArrayOf(42))
            dataCount = 2
            elementSegments += ElementSegment(
                tableIndex = 0,
                offset = null,
                mode = ElementMode.Passive(FuncRefType),
                exprs = listOf(listOf(RefFunc(0))),
            )
            functions += Function(0, emptyList(), listOf(DataDrop(0), ElementDrop(0)))
            exports += Export("drop", ExportDesc.Function(0))
            for ((name, index, length) in listOf(Triple("first", 0, 1), Triple("empty", 0, 0), Triple("other", 1, 1))) {
                functions += Function(
                    0, emptyList(),
                    listOf(I32Const(0), I32Const(0), I32Const(length), MemoryInit(index, 0)),
                )
                exports += Export(name, ExportDesc.Function(functions.lastIndex))
            }
        }
        for (config in dispatchConfigs()) {
            val guest = Instance(Store(config), module, ResolvedImports())
            guest.invoke("first")
            assertEquals(7, guest.memories.single().loadByte(0))
            assertEquals(1, guest.elementSegments.single().size)
            guest.invoke("drop")
            val data = guest.dataSegments.first()
            val elements = guest.elementSegments.single()
            assertEquals(0, data.rawInit.size)
            assertEquals(0, elements.size)
            guest.invoke("drop")
            assertSame(data, guest.dataSegments.first())
            assertSame(elements, guest.elementSegments.single())
            guest.invoke("empty")
            guest.invoke("other")
            assertEquals(42, guest.memories.single().loadByte(0))
            val failure = assertFailsWith<ExecutionTrap> { guest.invoke("first") }
            assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, failure.kind)
            assertEquals(42, guest.memories.single().loadByte(0))
            assertEquals(1, module.dataSegments.first().rawInit.size)
        }
    }

    private fun dispatchConfigs(): List<StoreConfig> = listOf(
        StoreConfig(),
        StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent),
        StoreConfig(fuelEnabled = true, initialFuel = 1_000, instructionCosts = InstructionCostTable { 1L }),
    )

    @Test
    fun memory64BulkOperationsUseWideAddressesAndLengths(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            memories += Memory(
                MemoryType(
                    Limits(1uL, 1uL, indexType = IndexType.I64),
                ),
            )
            dataSegments += DataSegment(DataMode.Passive, byteArrayOf(1, 2, 3))
            dataCount = 1
            functions += Function(
                0,
                emptyList(),
                listOf(
                    I64Const(10),
                    I32Const(0),
                    I32Const(3),
                    MemoryInit(0, 0),
                    I64Const(20),
                    I32Const(0x7F),
                    I64Const(3),
                    MemoryFill(0),
                    I64Const(30),
                    I64Const(10),
                    I64Const(3),
                    MemoryCopy(0, 0),
                    I64Const(30),
                    Load(0x28, align = 0, offset = 0uL, memoryIndex = 0),
                ),
            )
            exports += Export("bulk64", ExportDesc.Function(0))
        }

        assertEquals(
            listOf(Value.I32(0x0003_0201)),
            Instance(module).invoke("bulk64"),
        )
    }

    @Test
    fun table64OperationsAndIndirectCallsUseWideIndices(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            types += FuncType(emptyList(), listOf(ValType.I64))
            tables += Table(
                TableType(
                    FuncRefType,
                    Limits(1uL, 4uL, indexType = IndexType.I64),
                ),
            )
            functions += Function(0, emptyList(), listOf(I32Const(42)))
            functions += Function(
                0,
                emptyList(),
                listOf(I64Const(0), CallIndirect(typeIndex = 0, tableIndex = 0)),
            )
            functions += Function(
                1,
                emptyList(),
                listOf(
                    I64Const(0),
                    RefNull(HeapType.Func),
                    I64Const(1),
                    TableFill(0),
                    I64Const(0),
                    I64Const(0),
                    I64Const(1),
                    TableCopy(0, 0),
                    RefNull(HeapType.Func),
                    I64Const(2),
                    TableGrow(0),
                    Drop(),
                    TableSize(0),
                ),
            )
            exports += Export("target", ExportDesc.Function(0))
            exports += Export("call64", ExportDesc.Function(1))
            exports += Export("table64", ExportDesc.Function(2))
        }
        val instance = Instance(module)
        instance.tables.single().set(0, Value.Ref.Func(0, instance))

        assertEquals(listOf(Value.I32(42)), instance.invoke("call64"))
        assertEquals(listOf(Value.I64(3)), instance.invoke("table64"))
    }

    @Test
    fun activeAndDeclarativeSegmentsAreDroppedAtInstantiation(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            memories += Memory(MemoryType(Limits(1u, 1u)))
            tables += Table(TableType(FuncRefType, Limits(1u, 1u)))
            functions += Function(0, emptyList(), listOf(I32Const(42)))
            functions += Function(
                0,
                emptyList(),
                listOf(
                    I32Const(8),
                    I32Const(0),
                    I32Const(1),
                    MemoryInit(0, 0),
                    I32Const(1),
                ),
            )
            functions += Function(
                0,
                emptyList(),
                listOf(
                    I32Const(0),
                    I32Const(0),
                    I32Const(1),
                    TableInit(0, 0),
                    I32Const(1),
                ),
            )
            functions += Function(
                0,
                emptyList(),
                listOf(
                    I32Const(0),
                    I32Const(0),
                    I32Const(1),
                    TableInit(1, 0),
                    I32Const(1),
                ),
            )
            dataSegments += DataSegment(
                DataMode.Active(0, listOf(I32Const(0))),
                byteArrayOf(7),
            )
            dataCount = 1
            elementSegments += ElementSegment(
                tableIndex = 0,
                offset = listOf(I32Const(0)),
                mode = ElementMode.Active(0, listOf(I32Const(0))),
                exprs = listOf(listOf(RefFunc(0))),
                activeType = FuncRefType,
            )
            elementSegments += ElementSegment(
                tableIndex = 0,
                offset = null,
                mode = ElementMode.Declarative(FuncRefType),
                exprs = listOf(listOf(RefFunc(0))),
            )
            exports += Export("activeData", ExportDesc.Function(1))
            exports += Export("activeElement", ExportDesc.Function(2))
            exports += Export("declarativeElement", ExportDesc.Function(3))
        }
        val instance = Instance(module)

        assertEquals(7, instance.memories.single().loadByte(0))
        assertIs<Value.Ref.Func>(instance.tables.single().get(0))
        assertEquals(
            TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS,
            assertFailsWith<WasmTrap> { instance.invoke("activeData") }.kind,
        )
        assertEquals(
            TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS,
            assertFailsWith<WasmTrap> { instance.invoke("activeElement") }.kind,
        )
        assertEquals(
            TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS,
            assertFailsWith<WasmTrap> { instance.invoke("declarativeElement") }.kind,
        )
    }

    @Test
    fun evaluateEveryElementIncludingDeclarationsBeforeAnyImportedTableWrite() {
        val tableType = TableType(AnyRefType, Limits(1u, null))
        for (mode in listOf(ElementMode.Declarative(AnyRefType), ElementMode.Passive(AnyRefType))) {
            val module = validatedModule {
                types += StructType(emptyList())
                imports += Import("host", "table", ImportDesc.Table(tableType))
                val offset = listOf(I32Const(0))
                elementSegments += ElementSegment(
                    0, offset, ElementMode.Active(0, offset), listOf(listOf(I32Const(7), RefI31)), AnyRefType,
                )
                elementSegments += ElementSegment(0, null, mode, listOf(listOf(StructNew(0))))
            }
            val limited = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = 0)))
            val table = TableInstance(tableType)
            val failure = assertFailsWith<InstantiationFailure> {
                Instance(limited, module, ResolvedImports(tables = listOf(table)))
            }
            assertEquals(TrapKind.GC_HEAP_EXHAUSTED, assertIs<WasmTrap>(failure.cause).kind)
            assertTrue(table.get(0).isNullRef())
            limited.cancel()

            val store = Store()
            val guest = Instance(store, module, ResolvedImports(tables = listOf(table)))
            assertEquals(Value.Ref.I31(7), table.get(0))
            assertEquals(1L, store.gcHeapStats().allocatedObjects)
            assertTrue(guest.elementSegments[0].isEmpty())
            assertEquals(if (mode is ElementMode.Passive) 1 else 0, guest.elementSegments[1].size)
            store.cancel()
        }
    }

    @Test
    fun failingActiveElementSegmentDoesNotPartiallyMutateImportedTable(): Unit = runBlocking {
        val tableType = TableType(FuncRefType, Limits(10uL, 10uL))
        val importedTable = TableInstance(tableType)
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            imports += Import("host", "table", ImportDesc.Table(tableType))
            functions += Function(0, emptyList(), emptyList())
            elementSegments += ElementSegment(
                tableIndex = 0,
                offset = listOf(I32Const(7)),
                mode = ElementMode.Active(0, listOf(I32Const(7))),
                exprs = listOf(listOf(RefFunc(0))),
                activeType = FuncRefType,
            )
            elementSegments += ElementSegment(
                tableIndex = 0,
                offset = listOf(I32Const(8)),
                mode = ElementMode.Active(0, listOf(I32Const(8))),
                exprs = List(5) { listOf(RefFunc(0)) },
                activeType = FuncRefType,
            )
        }

        assertFailsWith<InstantiationFailure> {
            Instance(
                Store(),
                module,
                ResolvedImports(tables = listOf(importedTable)),
            )
        }
        assertIs<Value.Ref.Func>(importedTable.get(7))
        assertTrue(importedTable.get(8).isNullRef())
        assertTrue(importedTable.get(9).isNullRef())
    }

    @Test
    fun emptyActiveElementSegmentPastTableEndFailsInstantiation() {
        val module = validatedModule {
            tables += Table(TableType(FuncRefType, Limits(0uL, 0uL)))
            elementSegments += ElementSegment(
                tableIndex = 0,
                offset = listOf(I32Const(1)),
                mode = ElementMode.Active(0, listOf(I32Const(1))),
                exprs = emptyList(),
                activeType = FuncRefType,
            )
        }

        val failure = assertFailsWith<InstantiationFailure> { Instance(module) }
        assertEquals(
            TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS,
            assertIs<WasmTrap>(failure.cause).kind,
        )
    }

    @Test
    fun indirectCallPastTableEndUsesUndefinedElementTrap(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            tables += Table(TableType(FuncRefType, Limits(1uL, 1uL)))
            functions += Function(
                typeIndex = 0,
                locals = emptyList(),
                body = listOf(I32Const(1), CallIndirect(typeIndex = 0, tableIndex = 0)),
            )
            exports += Export("call", ExportDesc.Function(0))
        }

        assertEquals(
            TrapKind.UNDEFINED_ELEMENT,
            assertFailsWith<WasmTrap> { Instance(module).invoke("call") }.kind,
        )
    }

    @Test
    fun callRefNullUsesTheTypedFunctionReferenceTrap(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            functions += Function(0, emptyList(), listOf(RefNull(HeapType.Index(0)), CallRef(0)))
            functions += Function(
                0,
                emptyList(),
                listOf(RefNull(HeapType.Index(0)), CallRef(0, tail = true)),
            )
            exports += Export("call", ExportDesc.Function(0))
            exports += Export("return_call", ExportDesc.Function(1))
        }
        val instance = Instance(module)

        assertEquals(
            TrapKind.NULL_FUNCTION_REFERENCE,
            assertFailsWith<WasmTrap> { instance.invoke("call") }.kind,
        )
        assertEquals(
            TrapKind.NULL_FUNCTION_REFERENCE,
            assertFailsWith<WasmTrap> { instance.invoke("return_call") }.kind,
        )
    }

    @Test
    fun budgetedFuelChargesTheSameTotalAtEveryCheckpointInterval(): Unit = runBlocking {
        val module = countingLoopModule()
        val charged = CHECKPOINT_INTERVALS.map { interval ->
            consumedFuel(module, "count", 40, interval)
        }

        assertTrue(charged.first() > 0, "the workload must burn fuel")
        assertEquals(1, charged.distinct().size, "fuel charged per interval: $charged")
    }

    @Test
    fun budgetedFuelChargesWhatThePerInstructionMeteredLoopCharges(): Unit = runBlocking {
        val unitCost = InstructionCostTable { 1L }

        val loop = countingLoopModule()
        assertEquals(
            consumedFuel(loop, "count", 40, 16_384, unitCost),
            consumedFuel(loop, "count", 40, 16_384),
        )

        val recursive = recursiveCountdownModule(tail = false)
        assertEquals(
            consumedFuel(recursive, "countdown", 25, 16_384, unitCost),
            consumedFuel(recursive, "countdown", 25, 16_384),
        )
    }

    @Test
    fun budgetedFuelRunsOutOnTheSameInstructionAtEveryCheckpointInterval(): Unit = runBlocking {
        val module = countingLoopModule()
        val exactCost = consumedFuel(module, "count", 40, 16_384)

        CHECKPOINT_INTERVALS.forEach { interval ->
            val sufficient = fuelledStore(interval, exactCost)
            assertEquals(
                listOf(Value.I32(40)),
                Instance(sufficient, module, ResolvedImports())
                    .invoke("count", listOf(Value.I32(40))),
                "interval $interval must finish on exactly $exactCost fuel",
            )
            assertEquals(0, sufficient.fuel)

            assertFailsWith<OutOfFuel>("interval $interval must trap one instruction short") {
                Instance(fuelledStore(interval, exactCost - 1), module, ResolvedImports())
                    .invoke("count", listOf(Value.I32(40)))
            }
        }
    }

    private fun fuelledStore(
        checkpointInterval: Int,
        initialFuel: Long,
        instructionCosts: InstructionCostTable? = null,
    ): Store = Store(
        StoreConfig(
            checkpointInterval = checkpointInterval,
            fuelEnabled = true,
            initialFuel = initialFuel,
            instructionCosts = instructionCosts,
        ),
    )

    private suspend fun consumedFuel(
        module: Module,
        export: String,
        argument: Int,
        checkpointInterval: Int,
        instructionCosts: InstructionCostTable? = null,
    ): Long {
        val store = fuelledStore(checkpointInterval, FUEL_BUDGET, instructionCosts)
        Instance(store, module, ResolvedImports())
            .invoke(export, listOf(Value.I32(argument)))
        return FUEL_BUDGET - store.fuel
    }

    /** `while (n != 0) { total++; n-- }` — loop back edges plus straight-line arithmetic. */
    private fun countingLoopModule(): Module = validatedModule {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        functions += Function(
            typeIndex = 0,
            locals = listOf(ValType.I32),
            body = listOf(
                Block(
                    BlockType.Empty,
                    listOf(
                        Loop(
                            BlockType.Empty,
                            listOf(
                                LocalGet(0),
                                Numeric(0x45),
                                BrIf(1),
                                LocalGet(1),
                                I32Const(1),
                                Numeric(0x6A),
                                LocalSet(1),
                                LocalGet(0),
                                I32Const(1),
                                Numeric(0x6B),
                                LocalSet(0),
                                Br(0),
                            ),
                        ),
                    ),
                ),
                LocalGet(1),
            ),
        )
        exports += Export("count", ExportDesc.Function(0))
    }

    private fun recursiveCountdownModule(tail: Boolean): Module = validatedModule {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        val recurse: Instr =
            Call(0, tail)
        functions += Function(
            typeIndex = 0,
            locals = emptyList(),
            body = listOf(
                LocalGet(0),
                Numeric(0x45),
                If(
                    BlockType.Single(ValType.I32),
                    thenBody = listOf(I32Const(0)),
                    elseBody = listOf(
                        LocalGet(0),
                        I32Const(1),
                        Numeric(0x6B),
                        recurse,
                    ),
                ),
            ),
        )
        exports += Export("countdown", ExportDesc.Function(0))
    }

    private fun constantModule(): Module = validatedModule {
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(0, emptyList(), listOf(I32Const(7)))
        exports += Export("value", ExportDesc.Function(0))
    }

    private fun importedFunctionModule(type: FuncType): Module = validatedModule {
        types += type
        imports += Import("host", "function", ImportDesc.Function(0))
        exports += Export("host", ExportDesc.Function(0))
    }

    private companion object {
        val CHECKPOINT_INTERVALS = listOf(1, 3, 64, 16_384)
        const val FUEL_BUDGET: Long = 1_000_000
    }
}

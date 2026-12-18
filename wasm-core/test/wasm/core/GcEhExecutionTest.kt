package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.CatchClause
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.LegacyCatch
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.Tag
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class GcEhExecutionTest {
    @Test
    fun i31ChecksPreserveTheSignedPayloadAndCastTrapPc(): Unit = runBlocking {
        val typesToCheck = listOf(HeapType.I31, HeapType.Eq, HeapType.Any, HeapType.Struct)
        val module = validatedModule {
            types += FuncType(emptyList(), List(5) { ValType.I32 })
            types += FuncType(emptyList(), emptyList())
            functions += Function(0, emptyList(), buildList {
                for (heap in typesToCheck) {
                    add(I32Const(-7))
                    add(Gc(28))
                    add(RefTest(RefType(heap, nullable = false)))
                }
                add(I32Const(-7))
                add(Gc(28))
                add(RefCast(RefType(HeapType.I31, nullable = false)))
                add(Gc(29))
            })
            functions += Function(1, emptyList(), listOf(
                I32Const(3), Gc(28), RefCast(RefType(HeapType.Struct, nullable = true)), Drop(),
            ))
        }
        val metered = StoreConfig(fuelEnabled = true, initialFuel = 100, instructionCosts = InstructionCostTable { 1L })
        for (config in listOf(StoreConfig(), metered)) {
            val store = Store(config)
            try {
                val instance = Instance(store, module, ResolvedImports())
                assertEquals(listOf(1, 1, 1, 0, -7).map { Value.I32(it) }, instance.invokeFunction(0))
                val trap = assertFailsWith<ExecutionTrap> { instance.invokeFunction(1) }
                assertEquals(TrapKind.CAST_FAILURE, trap.kind)
                assertEquals(2, trap.guestStack.single().instructionIndex)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun aCatchToALoopParksWithItsPayloadAndNoTryFrame(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), emptyList())
            types += FuncType(emptyList(), listOf(ValType.I32))
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            tags += Tag(typeIndex = 0)
            val handler = TryTable(
                BlockType.Empty,
                catches = listOf(CatchClause.Tagged(0, depth = 1, withReference = false)),
                body = listOf(I32Const(0), Throw(0)),
            )
            val next = If(BlockType.Single(ValType.I32), listOf(handler, Unreachable), listOf(I32Const(42)))
            functions += Function(1, emptyList(), listOf(I32Const(1), Loop(BlockType.TypeIndex(2), listOf(next))))
        }
        for (costs in listOf(null, InstructionCostTable { 1L })) {
            val requested = CompletableDeferred<PauseHandle>()
            val listener = object : ExecutionListener {
                override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                    if (store.stack.frames.last().controls.last().kind == ControlKind.Loop) {
                        requested.complete(store.requestPause())
                    }
                }
            }
            val config = StoreConfig(
                fuelEnabled = true, initialFuel = 24, instructionCosts = costs,
                limits = ExecutionLimits(maxValueStackSlots = 1),
            )
            val guest = Instance(Store(config.copy(listener = listener)), module, ResolvedImports())
            val target = Instance(Store(config), module, ResolvedImports())
            try {
                val invocation = async { guest.invokeFunction(0) }
                val pause = withTimeout(10_000) { requested.await().also { it.awaitPaused() } }
                val snapshot = try {
                    guest.store.captureSnapshotState(guest)
                } finally {
                    pause.resume()
                }
                val controls = snapshot.frames.single().controls
                assertEquals(2, controls.size)
                assertEquals(0, controls.last().pc)
                assertEquals(listOf(Value.I32(0)), snapshot.valueStack())
                assertEquals(18L, snapshot.fuel)
                target.store.restoreSnapshotState(target, snapshot)
                assertEquals(listOf(Value.I32(42)), target.resume())
                assertEquals(listOf(Value.I32(42)), invocation.await())
                assertEquals(16L, guest.store.fuel)
                assertEquals(guest.store.fuel, target.store.fuel)
            } finally {
                guest.store.cancel()
                target.store.cancel()
            }
        }
    }

    @Test
    fun catchRefChargesTheImplicitExceptionSlotBeforeTransferring() = runBlocking {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), emptyList())
            types += FuncType(emptyList(), listOf(ValType.I32))
            types += FuncType(emptyList(), listOf(ValType.I32, RefType(HeapType.Exn, nullable = false)))
            tags += Tag(typeIndex = 0)
            val handler = TryTable(
                BlockType.Empty,
                catches = listOf(CatchClause.Tagged(0, depth = 0, withReference = true)),
                body = listOf(I32Const(42), Throw(0)),
            )
            val body = Block(BlockType.TypeIndex(2), listOf(handler, Unreachable))
            functions += Function(1, emptyList(), listOf(body, Drop()))
        }
        val limited = Store(StoreConfig(limits = ExecutionLimits(maxValueStackSlots = 1)))
        val guest = Instance(limited, module, ResolvedImports())
        val trap = assertFailsWith<ExecutionTrap> { guest.invokeFunction(0) }
        assertEquals(TrapKind.STACK_EXHAUSTED, trap.kind)
        assertEquals(listOf(Value.I32(42)), Instance(module).invokeFunction(0))
    }

    @Test
    fun gcArrayAndI31InstructionsExecute(): Unit = runBlocking {
        val module = validatedModule {
            types += ArrayType(FieldType(StorageType.Value(ValType.I32), Mutability.VAR))
            types += FuncType(emptyList(), listOf(ValType.I32))
            functions += Function(
                typeIndex = 1,
                locals = emptyList(),
                body = listOf(
                    I32Const(7),
                    I32Const(3),
                    Gc(6, firstIndex = 0),
                    I32Const(1),
                    Gc(11, firstIndex = 0),
                    Gc(28),
                    Gc(29),
                ),
            )
        }

        assertEquals(listOf(Value.I32(7)), Instance(module).invokeFunction(0))
    }

    @Test
    fun standardizedTryTableCatchesTypedGuestException(): Unit = runBlocking {
        val module = exceptionModule { tagIndex ->
            TryTable(
                blockType = BlockType.Single(ValType.I32),
                catches = listOf(CatchClause.Tagged(tagIndex, depth = 0, withReference = false)),
                body = listOf(I32Const(42), Throw(tagIndex)),
            )
        }

        assertEquals(listOf(Value.I32(42)), Instance(module).invokeFunction(0))
    }

    @Test
    fun tryTableCatchRefBranchesToTheOuterLabelWithANonNullException(): Unit = runBlocking {
        val nonNullException = RefType(HeapType.Exn, nullable = false)
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            types += FuncType(emptyList(), listOf(ValType.I32))
            tags += Tag(typeIndex = 0)
            functions += Function(
                typeIndex = 1,
                locals = emptyList(),
                body = listOf(
                    Block(
                        blockType = BlockType.Single(nonNullException),
                        body = listOf(
                            TryTable(
                                blockType = BlockType.Empty,
                                catches = listOf(
                                    CatchClause.All(
                                        depth = 0,
                                        withReference = true,
                                    ),
                                ),
                                body = listOf(Throw(0)),
                            ),
                            Unreachable,
                        ),
                    ),
                    RefIsNull,
                ),
            )
        }

        assertEquals(
            listOf(Value.I32(0)),
            Instance(module).invokeFunction(0),
        )
    }

    @Test
    fun legacyTryCatchExecutesCatchBody(): Unit = runBlocking {
        val module = exceptionModule { tagIndex ->
            LegacyTry(
                blockType = BlockType.Single(ValType.I32),
                body = listOf(I32Const(23), Throw(tagIndex)),
                catches = listOf(LegacyCatch(tagIndex, emptyList())),
                catchAll = null,
                delegateDepth = null,
            )
        }

        assertEquals(listOf(Value.I32(23)), Instance(module).invokeFunction(0))
    }

    @Test
    fun legacyCatchReplacesTheTryBodyHotPlan(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            types += FuncType(emptyList(), listOf(ValType.I32))
            tags += Tag(typeIndex = 0)
            functions += Function(
                typeIndex = 1,
                locals = listOf(ValType.I32),
                body = listOf(
                    LegacyTry(
                        blockType = BlockType.Single(ValType.I32),
                        body = listOf(
                            LocalGet(0),
                            I32Const(1),
                            Numeric(0x6A),
                            Drop(),
                            Throw(0),
                        ),
                        catches = listOf(
                            LegacyCatch(
                                tagIndex = 0,
                                body = listOf(
                                    LocalGet(0),
                                    I32Const(1),
                                    If(
                                        blockType = BlockType.Empty,
                                        thenBody = emptyList(),
                                        elseBody = emptyList(),
                                    ),
                                ),
                            ),
                        ),
                        catchAll = null,
                        delegateDepth = null,
                    ),
                ),
            )
        }

        assertEquals(listOf(Value.I32(0)), Instance(module).invokeFunction(0))
    }

    @Test
    fun nullReferenceBranchesUseTheirSpecifiedFallthroughStack(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32, FuncRefType))
            types += FuncType(emptyList(), listOf(ValType.I32, ValType.I32))
            types += FuncType(emptyList(), listOf(ValType.I32))
            functions += Function(
                1,
                emptyList(),
                listOf(
                    Block(
                        BlockType.TypeIndex(0),
                        listOf(
                            I32Const(42),
                            RefNull(HeapType.Func),
                            BrOnNonNull(0),
                            RefNull(HeapType.Func),
                        ),
                    ),
                    RefIsNull,
                ),
            )
            functions += Function(
                2,
                emptyList(),
                listOf(
                    Block(
                        BlockType.Single(ValType.I32),
                        listOf(
                            I32Const(23),
                            RefNull(HeapType.Func),
                            BrOnNull(0),
                            Drop(),
                        ),
                    ),
                ),
            )
        }

        assertEquals(
            listOf(Value.I32(42), Value.I32(1)),
            Instance(module).invokeFunction(0),
        )
        assertEquals(listOf(Value.I32(23)), Instance(module).invokeFunction(1))
    }

    @Test
    fun indexedReferenceCastsAndCastBranchesExecute(): Unit = runBlocking {
        val source = RefType(HeapType.Index(0), nullable = true)
        val cast = RefType(HeapType.Index(1), nullable = false)
        val module = validatedModule {
            types += StructType(emptyList(), isFinal = false)
            types += StructType(emptyList(), supertypes = listOf(0))
            types += FuncType(emptyList(), listOf(ValType.I32, cast))
            types += FuncType(emptyList(), listOf(ValType.I32, source))
            types += FuncType(
                emptyList(),
                listOf(ValType.I32, ValType.I32, ValType.I32, ValType.I32),
            )
            functions += Function(
                4,
                listOf(source),
                listOf(
                    Gc(0, firstIndex = 1),
                    LocalSet(0),
                    LocalGet(0),
                    RefTest(cast),
                    LocalGet(0),
                    RefCast(cast),
                    RefIsNull,
                    Block(
                        BlockType.TypeIndex(2),
                        listOf(
                            I32Const(7),
                            LocalGet(0),
                            BrOnCast(0, source, cast),
                            Drop(),
                            Drop(),
                            I32Const(9),
                            Gc(0, firstIndex = 1),
                        ),
                    ),
                    Drop(),
                    Gc(0, firstIndex = 0),
                    LocalSet(0),
                    Block(
                        BlockType.TypeIndex(3),
                        listOf(
                            I32Const(11),
                            LocalGet(0),
                            BrOnCast(0, source, cast, onFailure = true),
                            Drop(),
                            Drop(),
                            I32Const(13),
                            Gc(0, firstIndex = 0),
                        ),
                    ),
                    Drop(),
                ),
            )
        }

        assertEquals(
            listOf(Value.I32(1), Value.I32(0), Value.I32(7), Value.I32(11)),
            Instance(module).invokeFunction(0),
        )
    }

    @Test
    fun legacyRethrowDepthCountsInterveningLabels(): Unit = runBlocking {
        val module = exceptionModule { tagIndex ->
            LegacyTry(
                blockType = BlockType.Single(ValType.I32),
                body = listOf(
                    LegacyTry(
                        blockType = BlockType.Single(ValType.I32),
                        body = listOf(I32Const(42), Throw(tagIndex)),
                        catches = listOf(
                            LegacyCatch(
                                tagIndex,
                                listOf(Block(BlockType.Empty, listOf(Rethrow(1)))),
                            ),
                        ),
                        catchAll = null,
                        delegateDepth = null,
                    ),
                ),
                catches = listOf(LegacyCatch(tagIndex, emptyList())),
                catchAll = null,
                delegateDepth = null,
            )
        }

        assertEquals(listOf(Value.I32(42)), Instance(module).invokeFunction(0))
    }

    @Test
    fun linkedModulesShareNominalTagIdentity(): Unit = runBlocking {
        val store = Store()
        val producerModule = validatedModule {
            types += FuncType(listOf(ValType.I32), emptyList())
            types += FuncType(emptyList(), listOf(ValType.I32))
            tags += Tag(0)
            functions += Function(
                1,
                emptyList(),
                listOf(I32Const(77), Throw(0)),
            )
            exports += Export("tag", ExportDesc.Tag(0))
            exports += Export("throw", ExportDesc.Function(0))
        }
        val producer = Instance(store, producerModule, ResolvedImports())
        val linker = Linker().defineInstance("producer", producer)
        val consumerModule = validatedModule {
            types += FuncType(listOf(ValType.I32), emptyList())
            types += FuncType(emptyList(), listOf(ValType.I32))
            imports += Import("producer", "tag", ImportDesc.Tag(0, 0))
            imports += Import("producer", "throw", ImportDesc.Function(1))
            functions += Function(
                1,
                emptyList(),
                listOf(
                    TryTable(
                        BlockType.Single(ValType.I32),
                        listOf(CatchClause.Tagged(0, depth = 0, withReference = false)),
                        listOf(Call(0)),
                    ),
                ),
            )
            exports += Export("run", ExportDesc.Function(1))
        }
        val consumer = linker.instantiate(consumerModule, store)

        assertEquals(listOf(Value.I32(77)), consumer.invoke("run"))
    }

    @Test
    fun guestCatchAllCannotCatchHostExceptions(): Unit = runBlocking {
        val hostFailure = IllegalStateException("host bug")
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            imports += Import("host", "fail", ImportDesc.Function(0))
            functions += Function(
                0,
                emptyList(),
                listOf(
                    LegacyTry(
                        blockType = BlockType.Empty,
                        body = listOf(Call(0)),
                        catches = emptyList(),
                        catchAll = emptyList(),
                        delegateDepth = null,
                    ),
                ),
            )
            exports += Export("run", ExportDesc.Function(1))
        }
        val instance = Instance(
            Store(),
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) {
                        throw hostFailure
                    },
                ),
            ),
        )

        val escaped = assertFailsWith<IllegalStateException> {
            instance.invoke("run")
        }
        assertEquals(hostFailure, escaped)
    }

    @Test
    fun tryTableCatchAllCannotCatchHostExceptions(): Unit = runBlocking {
        val hostFailure = IllegalStateException("host bug")
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            imports += Import("host", "fail", ImportDesc.Function(0))
            functions += Function(
                0,
                emptyList(),
                listOf(
                    TryTable(
                        blockType = BlockType.Empty,
                        catches = listOf(CatchClause.All(depth = 0, withReference = false)),
                        body = listOf(Call(0)),
                    ),
                ),
            )
            exports += Export("run", ExportDesc.Function(1))
        }
        val instance = Instance(
            Store(),
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) {
                        throw hostFailure
                    },
                ),
            ),
        )

        val escaped = assertFailsWith<IllegalStateException> {
            instance.invoke("run")
        }
        assertEquals(hostFailure, escaped)
    }

    private fun exceptionModule(body: (Int) -> Instr): Module = validatedModule {
        types += FuncType(listOf(ValType.I32), emptyList())
        types += FuncType(emptyList(), listOf(ValType.I32))
        tags += Tag(typeIndex = 0)
        functions += Function(1, emptyList(), listOf(body(0)))
    }

    private fun validatedModule(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure).build(ByteArray(0)).also(ModuleValidator::validate)
}

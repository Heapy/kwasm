package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ArrayObject
import io.heapy.kwasm.GcArrayElements
import io.heapy.kwasm.GcStructFields
import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.GuestException
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstanceScopedHostSnapshotParticipant
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.PauseHandle
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeControlKind
import io.heapy.kwasm.RuntimeHostSnapshot
import io.heapy.kwasm.RuntimeInstanceSnapshot
import io.heapy.kwasm.RuntimeMemorySnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotModuleMismatch
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.StructObject
import io.heapy.kwasm.UncaughtWasmException
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.externalizeAny
import io.heapy.kwasm.externalizedGuestOrNull
import io.heapy.kwasm.wat.WatComposer
import io.heapy.kwasm.snapshotSha256
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class SnapshotTest {
    @Test
    fun malformedUtf8InTheHeaderIsAFormatError() {
        val target = Instance(snapshotStore(), Module.decode(WatComposer.compose("(module)")), ResolvedImports())
        val bytes = SnapshotBinary.encode(
            target, target.store, graphState(target, emptyList()), null, SnapshotLimits(), emptyList(),
        )
        // 8-byte magic, format u16, flags u64, length u16, then the runtime version.
        for (invalid in listOf(0x80, 0xdf, 0xff)) {
            val changed = bytes.copyOf().also { it[20] = invalid.toByte() }
            val error = assertFailsWith<SnapshotFormatException> { KwasmSnapshot.inspect(changed) }
            assertTrue(error.message.orEmpty().contains("runtime version"))
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(changed, target) }
            assertEquals(StoreStatus.Idle, target.store.status.value)
        }
    }

    @Test
    fun hostParticipantIdentifiersMustRoundTripAsStrictUtf8() {
        val target = Instance(snapshotStore(), Module.decode(WatComposer.compose("(module)")), ResolvedImports())
        fun encode(id: String) = SnapshotBinary.encode(
            target, target.store, graphState(target, emptyList()), null, SnapshotLimits(),
            listOf(RuntimeHostSnapshot(id, byteArrayOf())),
        )
        val id = "host.π.🌏"
        val bytes = encode(id)
        val decoded = SnapshotBinary.decode(bytes, null, SnapshotLimits())
        assertEquals(id, decoded.hostStates.single().participantId)
        val pattern = id.encodeToByteArray()
        val offset = (0..bytes.size - pattern.size).first { start ->
            pattern.indices.all { i -> bytes[start + i] == pattern[i] }
        }
        bytes[offset] = 0xff.toByte()
        val failure = assertFailsWith<SnapshotFormatException> {
            SnapshotBinary.decode(bytes, null, SnapshotLimits())
        }
        assertTrue(failure.message.orEmpty().contains("host participant 0 id"))
    }

    @Test
    fun unpairedSurrogatesCannotSilentlyChangeAParticipantId() {
        val target = Instance(snapshotStore(), Module.decode(WatComposer.compose("(module)")), ResolvedImports())
        assertFailsWith<SnapshotStateException> {
            SnapshotBinary.encode(
                target, target.store, graphState(target, emptyList()), null, SnapshotLimits(),
                listOf(RuntimeHostSnapshot("host." + 0xd800.toChar(), byteArrayOf())),
            )
        }
    }

    @Test
    fun captureIntoReusesAnOffsetRangeWithAndWithoutDeferredPayloads(): Unit = runBlocking {
        for (fields in listOf("", """(memory 1) (data "saved")""")) {
            val module = Module.decode(
                WatComposer.compose("""(module $fields (func (export "run") (result i32) i32.const 42))"""),
            )
            val store = snapshotStore()
            val source = Instance(store, module, ResolvedImports())
            val memory = source.memories.firstOrNull()?.borrowBytes()
            memory?.fill(11)
            val pause = store.requestPause()
            val invocation = async { source.invoke("run") }
            pause.awaitPaused()
            store.awaitSnapshotCapturable()
            try {
                val expected = KwasmSnapshot.capture(source)
                val dst = ByteArray(expected.size + 10) { 99 }
                val written = KwasmSnapshot.captureInto(source, dst, 7)
                assertEquals(expected.size, written)
                assertContentEquals(expected, dst.copyOfRange(7, 7 + written))
                assertContentEquals(ByteArray(7) { 99 }, dst.copyOfRange(0, 7))
                assertContentEquals(ByteArray(3) { 99 }, dst.copyOfRange(7 + written, dst.size))

                memory?.fill(27)
                assertContentEquals(expected, dst.copyOfRange(7, 7 + written))
                val next = KwasmSnapshot.capture(source)
                assertEquals(next.size, KwasmSnapshot.captureInto(source, dst, 10))
                assertContentEquals(next, dst.copyOfRange(10, dst.size))

                val exact = ByteArray(next.size)
                assertEquals(exact.size, KwasmSnapshot.captureInto(source, exact))
                val restored = KwasmSnapshot.restore(exact, module, snapshotStore(), ResolvedImports())
                exact.fill(0)
                if (memory != null) assertContentEquals(memory, restored.memories.single().borrowBytes())
                assertEquals(listOf(Value.I32(42)), restored.resume())
            } finally {
                invocation.cancelAndJoin()
            }
        }
    }

    @Test
    fun captureIntoRejectsBadRangesBeforeChangingThePreviousSnapshot(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""(module (memory 1) (func (export "run") nop))"""))
        val source = Instance(snapshotStore(), module, ResolvedImports())
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        pause.awaitPaused()
        source.store.awaitSnapshotCapturable()
        try {
            val saved = KwasmSnapshot.capture(source)
            val dst = saved.copyOf()
            val memory = source.memories.single().borrowBytes().apply { fill(21) }
            for (offset in listOf(-1, Int.MIN_VALUE, dst.size + 1, Int.MAX_VALUE)) {
                assertFailsWith<IllegalArgumentException> { KwasmSnapshot.captureInto(source, dst, offset) }
            }
            for (offset in listOf(1, dst.size - 1, dst.size)) {
                assertFailsWith<SnapshotStateException> { KwasmSnapshot.captureInto(source, dst, offset) }
            }
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.captureInto(source, byteArrayOf()) }
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.captureInto(source, memory) }
            assertContentEquals(ByteArray(memory.size) { 21 }, memory)
            val limit = SnapshotLimits(maxSnapshotBytes = dst.size - 1)
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.captureInto(source, dst, limits = limit) }
            assertContentEquals(saved, dst)
            assertEquals(dst.size, KwasmSnapshot.captureInto(source, dst))
            assertContentEquals(KwasmSnapshot.capture(source), dst)
        } finally {
            invocation.cancelAndJoin()
        }
    }

    @Test
    fun suspendedStateRoundTripsWithExactModuleHashAndExternHooks(): Unit = runBlocking {
        val module = Module.decode(suspendModuleBytes())
        val release = CompletableDeferred<Unit>()
        val imports = ResolvedImports(
            functions = listOf(
                HostImport(FuncType(emptyList(), emptyList())) {
                    release.await()
                    emptyList()
                },
            ),
        )
        val store = snapshotStore()
        val instance = Instance(store, module, imports)
        instance.memories.single().storeByte(17, 0xAB)
        instance.tables.single().set(0, Value.Ref.Extern(77))
        instance.globals[0].set(Value.Ref.Extern(77))
        instance.globals[1].set(Value.F32(Float.fromBits(0x7FA1_2345)))

        val invocation = async { instance.invoke("run") }
        store.status.first { it == StoreStatus.InHostImport }
        store.awaitSnapshotCapturable()
        val hooks = integerHooks()
        val encoded = KwasmSnapshot.capture(instance, hooks)
        val buffer = ByteArray(encoded.size)
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.captureInto(instance, buffer) }
        assertContentEquals(ByteArray(buffer.size), buffer)
        assertEquals(encoded.size, KwasmSnapshot.captureInto(instance, buffer, hooks = hooks))
        assertContentEquals(encoded, buffer)
        val header = KwasmSnapshot.inspect(encoded)

        assertEquals(KwasmSnapshot.FORMAT_VERSION, header.formatVersion)
        assertContentEquals(snapshotSha256(module.encodedBytes()), header.moduleHash())
        assertEquals(
            GOLDEN_SUSPENDED_SNAPSHOT_SHA256,
            snapshotSha256(encoded).hex(),
            "the portable suspended-state fixture must encode identically on every target",
        )
        invocation.cancelAndJoin()

        val restoredStore = snapshotStore()
        val restored = KwasmSnapshot.restore(
            encoded,
            module,
            restoredStore,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) { emptyList() },
                ),
            ),
            hooks,
        )

        assertEquals(0xAB, restored.memories.single().loadByte(17))
        assertEquals(Value.Ref.Extern(77), restored.tables.single().get(0))
        assertEquals(Value.Ref.Extern(77), restored.globals[0].value)
        assertEquals(0x7FC0_0000, (restored.globals[1].value as Value.F32).v.toRawBits())
        assertEquals(StoreStatus.Paused, restoredStore.status.value)
        assertTrue(restoredStore.hasRestoredExecution)
        assertEquals(0, restoredStore.pendingImport?.functionIndex)

        // The format is deterministic for the same suspended state.
        assertContentEquals(encoded, KwasmSnapshot.capture(restored, hooks))
        assertEquals(emptyList(), restored.resume())
        assertEquals(StoreStatus.Idle, restoredStore.status.value)
        assertTrue(!restoredStore.hasRestoredExecution)
    }

    @Test
    fun hostCaptureChecksMetadataAndPayloadBudgetsBeforeCollectingMoreState(): Unit = runBlocking {
        val store = snapshotStore()
        // The passive segment is deferred until the writer allocates the final output.
        val module = Module.decode(WatComposer.compose("""(module (data "saved") (func (export "run") nop))"""))
        val instance = Instance(store, module, ResolvedImports())
        val calls = mutableListOf<String>()
        val shared = ByteArray(1024)
        for (id in listOf("cπ", "b", "a")) {
            store.registerHostSnapshotParticipant(
                instance,
                snapshotParticipant(id, capture = {
                    calls += id
                    when (id) {
                        "a" -> shared.apply { fill(42) }
                        "b" -> {
                            // A participant can reuse a previous callback's buffer.
                            shared.fill(0)
                            ByteArray(64) { it.toByte() }
                        }
                        else -> byteArrayOf()
                    }
                }) { HostSnapshotRestore {} },
            )
        }
        val pause = store.requestPause()
        val invocation = async { instance.invoke("run") }
        pause.awaitPaused()
        store.awaitSnapshotCapturable()
        try {
            // u32 count, three u16 names and u64 lengths, five UTF-8 bytes and the payloads.
            val sectionBytes = 4 + 3 * (2 + 8) + 5 + 1024 + 64
            val exact = SnapshotLimits(
                maxHostParticipants = 3, maxHostParticipantIdBytes = 3,
                maxHostParticipantStateBytes = 1024, maxSectionBytes = sectionBytes,
            )
            val encoded = KwasmSnapshot.capture(instance, limits = exact)
            assertEquals(listOf("a", "b", "cπ"), calls)
            val count = KwasmSnapshot.inspect(encoded).sectionCount
            val decoded = SnapshotBinary.decode(encoded, null, exact).hostStates
            assertEquals(calls, decoded.map { it.participantId })
            assertContentEquals(ByteArray(1024) { 42 }, decoded[0].payload())
            assertContentEquals(ByteArray(64) { it.toByte() }, decoded[1].payload())
            assertContentEquals(byteArrayOf(), decoded[2].payload())

            fun reject(limits: SnapshotLimits, vararg expected: String) {
                calls.clear()
                assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(instance, limits = limits) }
                assertEquals(expected.toList(), calls, "callbacks for $limits")
            }
            reject(exact.copy(maxHostParticipants = 2))
            reject(exact.copy(maxHostParticipantIdBytes = 2))
            reject(exact.copy(maxSections = count - 1))
            reject(exact.copy(maxHostParticipantStateBytes = 1023), "a")
            reject(exact.copy(maxSectionBytes = sectionBytes - 65), "a")
            reject(exact.copy(maxSectionBytes = sectionBytes - 1), "a", "b")
            reject(exact.copy(maxSnapshotBytes = encoded.size - 1), "a", "b")
            reject(exact.copy(maxSnapshotBytes = encoded.size - 65), "a")
            reject(exact.copy(maxSnapshotBytes = encoded.size - 1024 - 64 - 1))
            val destination = ByteArray(encoded.size) { 57 }
            calls.clear()
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.captureInto(instance, destination, offset = 1, limits = exact)
            }
            assertEquals(listOf("a", "b"), calls)
            assertContentEquals(ByteArray(encoded.size) { 57 }, destination)
            calls.clear()
            assertEquals(encoded.size, KwasmSnapshot.captureInto(instance, destination, limits = exact))
            assertEquals(listOf("a", "b", "cπ"), calls)
            assertContentEquals(encoded, destination)
            val full = exact.copy(maxSnapshotBytes = encoded.size)
            assertContentEquals(encoded, KwasmSnapshot.capture(instance, limits = full))
            assertContentEquals(encoded, KwasmSnapshot.capture(instance, limits = exact))
            encoded.fill(0)
            decoded[0].payload().fill(1)
            assertContentEquals(ByteArray(1024) { 42 }, decoded[0].payload())
        } finally {
            invocation.cancelAndJoin()
        }
    }

    @Test
    fun throwingHostCommitPoisonsTargetBeforeRuntimeStateIsInstalled(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose(straightLineModuleWat()))
        val sourceStore = snapshotStore()
        val source = Instance(sourceStore, module, ResolvedImports())
        sourceStore.registerHostSnapshotParticipant(
            source,
            snapshotParticipant("test.transaction") {
                HostSnapshotRestore {}
            },
        )
        val pause = sourceStore.requestPause()
        val invocation = async { source.invoke("run") }
        pause.awaitPaused()
        sourceStore.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(source)
        val count = KwasmSnapshot.inspect(encoded).sectionCount
        assertFailsWith<SnapshotStateException> {
            KwasmSnapshot.capture(source, limits = SnapshotLimits(maxSections = count - 1))
        }
        invocation.cancelAndJoin()

        val targetStore = snapshotStore()
        val target = Instance(targetStore, module, ResolvedImports())
        targetStore.registerHostSnapshotParticipant(
            target,
            snapshotParticipant("test.transaction") {
                HostSnapshotRestore { error("broken participant commit") }
            },
        )

        assertFailsWith<IllegalStateException> {
            KwasmSnapshot.restore(encoded, target)
        }
        assertTrue(targetStore.poisoned)
        assertFalse(targetStore.hasRestoredExecution)
    }

    @Test
    fun aStaleRestorePreservesNewFuelBeforeAndDuringHostCommit(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose(straightLineModuleWat()))
        val source = Instance(snapshotStore(), module, ResolvedImports())
        source.store.registerHostSnapshotParticipant(
            source,
            snapshotParticipant("test.refuel") { HostSnapshotRestore {} },
        )
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        val encoded = try {
            pause.awaitPaused()
            source.store.awaitSnapshotCapturable()
            KwasmSnapshot.capture(source)
        } finally {
            invocation.cancelAndJoin()
        }

        for (refuelAtCommit in listOf(false, true)) {
            val target = Instance(snapshotStore(), module, ResolvedImports())
            val initialFuel = target.store.fuel
            var committed = false
            target.store.registerHostSnapshotParticipant(
                target,
                snapshotParticipant("test.refuel") {
                    if (!refuelAtCommit) target.store.controller.addFuel(7)
                    HostSnapshotRestore {
                        committed = true
                        if (refuelAtCommit) target.store.addFuel(7)
                    }
                },
            )
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(encoded, target) }
            assertEquals(refuelAtCommit, committed)
            assertFalse(target.store.hasRestoredExecution)
            assertEquals(initialFuel + 7, target.store.fuel)
            if (refuelAtCommit) {
                assertTrue(target.store.poisoned)
            } else {
                assertEquals(StoreStatus.Idle, target.store.status.value)
                assertEquals(listOf(Value.I32(42)), target.invoke("run"))
            }
        }
    }

    @Test
    fun initialEntryPauseResumesTheUnexecutedRootInstruction(): Unit = runBlocking {
        assertPauseSnapshotMatchesUninterrupted(
            wat = straightLineModuleWat(),
            checkpointInterval = 16_384,
            pauseAtCheckpoint = 1,
        )
    }

    @Test
    fun straightLinePauseResumesAtTheExactProgramCounter(): Unit = runBlocking {
        assertPauseSnapshotMatchesUninterrupted(
            wat = straightLineModuleWat(),
            checkpointInterval = 1,
            // entry, before i32.const 40, before i32.const 2
            pauseAtCheckpoint = 3,
            fuelEnabled = true,
            initialFuel = 100,
        )
    }

    @Test
    fun loopBackEdgePauseResumesAtTheLoopHeader(): Unit = runBlocking {
        assertPauseSnapshotMatchesUninterrupted(
            wat = loopModuleWat(),
            checkpointInterval = 16_384,
            // entry, then the first taken br_if back-edge
            pauseAtCheckpoint = 2,
        )
    }

    @Test
    fun callCheckpointPreservesArgumentsAndReexecutesTheCall(): Unit = runBlocking {
        assertPauseSnapshotMatchesUninterrupted(
            wat = callModuleWat(),
            checkpointInterval = 16_384,
            // entry, then the mandatory checkpoint immediately before call
            pauseAtCheckpoint = 2,
            fuelEnabled = true,
            initialFuel = 100,
        )
    }

    @Test
    fun fuelWaitResumesTheInstructionThatCouldNotPayItsCost(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose(straightLineModuleWat()))
        val baselineStore = Store(
            StoreConfig(
                canonicalizeNaNs = true,
                fuelEnabled = true,
                initialFuel = 100,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ),
        )
        val baseline = Instance(baselineStore, module, ResolvedImports())
        val baselineResult = baseline.invoke("run")

        val sourceStore = Store(
            StoreConfig(
                canonicalizeNaNs = true,
                fuelEnabled = true,
                initialFuel = 0,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ),
        )
        val source = Instance(sourceStore, module, ResolvedImports())
        coroutineScope {
            val invocation = async { source.invoke("run") }
            sourceStore.status.first { it == StoreStatus.WaitingForFuel }
            sourceStore.awaitSnapshotCapturable()
            val encoded = KwasmSnapshot.capture(source)
            invocation.cancelAndJoin()

            val restoredStore = Store(
                StoreConfig(
                    canonicalizeNaNs = true,
                    fuelEnabled = true,
                    initialFuel = 0,
                    fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
                ),
            )
            val restored = KwasmSnapshot.restore(
                encoded,
                module,
                restoredStore,
                ResolvedImports(),
            )
            val resumed = async { restored.resume() }
            restoredStore.status.first { it == StoreStatus.WaitingForFuel }
            restoredStore.addFuel(100)

            assertEquals(baselineResult, resumed.await())
            assertEquals(
                baseline.globals.map { it.value },
                restored.globals.map { it.value },
            )
            assertEquals(baselineStore.fuel, restoredStore.fuel)
        }
    }

    @Test
    fun refusesModuleAndStoreConfigurationMismatches(): Unit = runBlocking {
        val module = Module.decode(suspendModuleBytes())
        val captured = capture(module)
        val semanticallySameButDifferentBytes = Module.decode(
            suspendModuleBytes() + byteArrayOf(0x00, 0x02, 0x01, 'x'.code.toByte()),
        )

        assertFailsWith<SnapshotModuleMismatch> {
            KwasmSnapshot.restore(
                captured,
                Instance(snapshotStore(), semanticallySameButDifferentBytes, noOpImports()),
                integerHooks(),
            )
        }
        assertFailsWith<SnapshotStateException> {
            KwasmSnapshot.restore(
                captured,
                Instance(
                    snapshotStore(maxFrames = 7),
                    module,
                    noOpImports(),
                ),
                integerHooks(),
            )
        }
    }

    @Test
    fun incompatibleRestoreDoesNotRehydrateExternRefs(): Unit = runBlocking {
        val module = Module.decode(suspendModuleBytes())
        val source = Instance(snapshotStore(), module, noOpImports())
        source.globals[0].set(Value.Ref.Extern(77))
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        pause.awaitPaused()
        source.store.awaitSnapshotCapturable()
        val codec = integerHooks()
        val encoded = KwasmSnapshot.capture(source, codec)
        invocation.cancelAndJoin()

        var calls = 0
        val hooks = object : SnapshotHooks by codec {
            override fun rehydrateExternRef(key: ByteArray): Int? {
                calls++
                return codec.rehydrateExternRef(key)
            }
        }
        val other = Module.decode(
            suspendModuleBytes() + byteArrayOf(0x00, 0x02, 0x01, 'x'.code.toByte()),
        )
        val target = Instance(snapshotStore(), other, noOpImports())
        assertFailsWith<SnapshotModuleMismatch> { KwasmSnapshot.restore(encoded, target, hooks) }
        assertEquals(0, calls)
        // The mismatch must remain visible even without a hook for the reference.
        assertFailsWith<SnapshotModuleMismatch> {
            KwasmSnapshot.restore(encoded, other, snapshotStore(), noOpImports())
        }
        val runtimeMismatch = encoded.copyOf().apply {
            // 8-byte magic, format u16, flags u64, length u16, then the runtime version.
            this[20] = 'x'.code.toByte()
        }
        val compatible = Instance(snapshotStore(), module, noOpImports())
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(runtimeMismatch, compatible, hooks) }
        assertEquals(0, calls)
        for (config in listOf(
            StoreConfig(canonicalizeNaNs = true, checkpointInterval = 17),
            StoreConfig(canonicalizeNaNs = true, fuelEnabled = true),
            StoreConfig(canonicalizeNaNs = true, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend),
        )) {
            val store = Store(config)
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(encoded, module, store, noOpImports(), hooks)
            }
            assertEquals(0, calls)
            assertEquals(StoreStatus.Idle, store.status.value)
        }
        assertEquals(StoreStatus.Idle, compatible.store.status.value)
        KwasmSnapshot.restore(encoded, compatible, hooks)
        assertEquals(1, calls)
        assertEquals(Value.Ref.Extern(77), compatible.globals[0].value)
        assertEquals(emptyList(), compatible.resume())
    }

    @Test
    fun restoreRequiresALiveAvailableTargetBeforeRehydratingReferences(): Unit = runBlocking {
        val module = Module.decode(suspendModuleBytes())
        val source = Instance(snapshotStore(), module, noOpImports())
        source.globals[0].set(Value.Ref.Extern(77))
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        val codec = integerHooks()
        var calls = 0
        val hooks = object : SnapshotHooks by codec {
            override fun rehydrateExternRef(key: ByteArray): Int? {
                calls++
                return codec.rehydrateExternRef(key)
            }
        }
        val encoded = try {
            pause.awaitPaused()
            source.store.awaitSnapshotCapturable()
            val bytes = KwasmSnapshot.capture(source, codec)
            // A parked invocation still owns the store.
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, source, hooks) }
            assertEquals(0, calls)
            bytes
        } finally {
            invocation.cancelAndJoin()
            pause.resume()
        }

        val target = Instance(snapshotStore(), module, noOpImports())
        val initial = target.globals[0].value
        target.store.cancel()
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(encoded, target, hooks) }
        assertFailsWith<SnapshotStateException> {
            KwasmSnapshot.restore(encoded, module, target.store, noOpImports(), hooks)
        }
        assertEquals(0, calls)
        assertEquals(initial, target.globals[0].value)
        assertFalse(target.store.hasRestoredExecution)

        // Cancelling one caller leaves the store lifetime intact. Restore is
        // the supported way to recover the poisoned store.
        assertTrue(source.store.poisoned)
        KwasmSnapshot.restore(encoded, source, hooks)
        assertEquals(1, calls)
        assertFailsWith<SnapshotStateException> {
            KwasmSnapshot.restore(encoded, module, source.store, noOpImports(), hooks)
        }
        assertEquals(1, calls)
        assertEquals(emptyList(), source.resume())
    }

    @Test
    fun cancellationDuringHostCommitCannotInstallAnUnusableContinuation(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose(straightLineModuleWat()))
        val source = Instance(snapshotStore(), module, ResolvedImports())
        source.store.registerHostSnapshotParticipant(
            source,
            snapshotParticipant("test.cancel") { HostSnapshotRestore {} },
        )
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        val encoded = try {
            pause.awaitPaused()
            source.store.awaitSnapshotCapturable()
            KwasmSnapshot.capture(source)
        } finally {
            invocation.cancelAndJoin()
        }
        val target = Instance(snapshotStore(), module, ResolvedImports())
        var commits = 0
        target.store.registerHostSnapshotParticipant(
            target,
            snapshotParticipant("test.cancel") {
                HostSnapshotRestore {
                    commits++
                    target.store.cancel()
                }
            },
        )
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(encoded, target) }
        assertEquals(1, commits)
        assertFalse(target.store.hasRestoredExecution)
        assertTrue(target.store.poisoned)
    }

    @Test
    fun hostParticipantStateRequiresAnAttachedInstanceBeforeRehydration(): Unit = runBlocking {
        val module = Module.decode(suspendModuleBytes())
        val source = Instance(snapshotStore(), module, noOpImports())
        source.globals[0].set(Value.Ref.Extern(27))
        val participant = snapshotParticipant("test.hooks") { HostSnapshotRestore {} }
        source.store.registerHostSnapshotParticipant(source, participant)
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        pause.awaitPaused()
        source.store.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(source, integerHooks())
        invocation.cancelAndJoin()

        // No hooks were provided. Report the incompatible overload first.
        val failure = assertFailsWith<SnapshotStateException> {
            KwasmSnapshot.restore(encoded, module, snapshotStore(), noOpImports())
        }
        assertTrue(failure.message.orEmpty().contains("existing-instance"), failure.message)
        val target = Instance(snapshotStore(), module, noOpImports())
        target.store.registerHostSnapshotParticipant(target, participant)
        KwasmSnapshot.restore(encoded, target, integerHooks())
        assertEquals(Value.Ref.Extern(27), target.globals[0].value)
        assertEquals(emptyList(), target.resume())
    }

    @Test
    fun externRefsRequireExplicitPortableHooks(): Unit = runBlocking {
        val module = Module.decode(suspendModuleBytes())
        val release = CompletableDeferred<Unit>()
        val store = snapshotStore()
        val instance = Instance(
            store,
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) {
                        release.await()
                        emptyList()
                    },
                ),
            ),
        )
        instance.tables.single().set(0, Value.Ref.Extern(9))
        instance.globals[0].set(Value.Ref.Extern(9))
        val invocation = async { instance.invoke("run") }
        store.status.first { it == StoreStatus.InHostImport }
        store.awaitSnapshotCapturable()

        val failure = assertFailsWith<SnapshotStateException> {
            KwasmSnapshot.capture(instance)
        }
        assertTrue(failure.message.orEmpty().contains("SnapshotHooks"))
        invocation.cancelAndJoin()
    }

    @Test
    fun capturedMemoryCanBeCopiedWithoutSharingMutableStorage() {
        val bytes = byteArrayOf(88, 1, 2, 3, 99)
        val memory = RuntimeMemorySnapshot(bytes, 1, 4)
        val memories = mutableListOf(memory)
        val state = RuntimeInstanceSnapshot(memories, emptyList(), emptyList(), emptyList(), emptyList())
        bytes.fill(0)
        memories.clear()
        memory.bytes().fill(42)
        val destination = ByteArray(5) { -1 }
        state.memories.single().copyInto(destination, 1)
        assertContentEquals(byteArrayOf(-1, 1, 2, 3, -1), destination)
        destination.fill(0)
        assertContentEquals(byteArrayOf(1, 2, 3), memory.bytes())
    }

    @Test
    fun restoreMemoryViewsExpireEvenOnFailureAndAreDisabledAroundCallbacks() {
        val store = snapshotStore()
        val module = Module.decode(WatComposer.compose("(module)"))
        val instance = Instance(store, module, ResolvedImports())
        val bytes = byteArrayOf(91, 1, 2, 3, 92)
        lateinit var slice: RuntimeMemorySnapshot
        for (fail in listOf(false, true)) {
            fun read() = store.restoreSnapshotBytes(bytes, null) { readMemory ->
                val view = checkNotNull(readMemory)
                assertFailsWith<IllegalArgumentException> { view(-1, 1) }
                assertFailsWith<IllegalArgumentException> { view(2, 1) }
                assertFailsWith<IllegalArgumentException> { view(0, 6) }
                slice = view(1, 4)
                assertContentEquals(byteArrayOf(1, 2, 3), slice.bytes())
                val destination = ByteArray(5)
                slice.copyInto(destination, 1)
                assertContentEquals(byteArrayOf(0, 1, 2, 3, 0), destination)
                if (fail) throw SnapshotStateException("rejected state")
                instance
            }
            if (fail) assertFailsWith<SnapshotStateException> { read() } else assertSame(instance, read())
            assertFailsWith<IllegalStateException> { slice.bytes() }
            assertFailsWith<IllegalStateException> { slice.copyInto(ByteArray(3), 0) }
        }
        store.restoreSnapshotBytes(bytes, integerHooks()) {
            assertTrue(it == null)
            instance
        }
        store.registerHostSnapshotParticipant(instance, snapshotParticipant("test.views") { HostSnapshotRestore {} })
        store.restoreSnapshotBytes(bytes, null) {
            assertTrue(it == null)
            instance
        }
    }

    @Test
    fun onlyMatchingPassiveDataCanBeInstalledAndInputStorageIsNeverRetained(): Unit = runBlocking {
        val module = Module.decode(
            WatComposer.compose(
                """(module (memory 1) (data "saved-payload")
                    (func (export "run") (result i32) i32.const 77))""",
            ),
        )
        val source = Instance(snapshotStore(), module, ResolvedImports())
        source.memories.single().storeByte(11, 99)
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        pause.awaitPaused()
        source.store.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(source)
        pause.resume()
        assertEquals(listOf(Value.I32(77)), invocation.await())

        val target = Instance(snapshotStore(), module, ResolvedImports())
        target.memories.single().storeByte(11, 42)
        val expected = encoded.copyOf()
        val marker = "saved-payload".encodeToByteArray()
        val offset = (0..encoded.size - marker.size).single { i ->
            marker.indices.all { j -> encoded[i + j] == marker[j] }
        }
        for (i in listOf(offset, offset + marker.lastIndex)) {
            val invalid = encoded.copyOf()
            invalid[i] = 0
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(invalid, target) }
            assertEquals(42, target.memories.single().loadByte(11))
            assertEquals(StoreStatus.Idle, target.store.status.value)
        }
        val fresh = KwasmSnapshot.restore(encoded, module, snapshotStore())
        KwasmSnapshot.restore(encoded, target)
        encoded.fill(0)
        for (instance in listOf(target, fresh)) {
            assertContentEquals(expected, KwasmSnapshot.capture(instance))
            assertEquals(99, instance.memories.single().loadByte(11))
            assertEquals(listOf(Value.I32(77)), instance.resume())
        }
    }

    @Test
    fun aParticipantCanReuseInputStorageWithoutChangingPreparedGuestMemory(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""(module (memory 1) (func (export "run") nop))"""))
        val source = Instance(snapshotStore(), module, ResolvedImports())
        source.memories.single().storeByte(12, 72)
        source.store.registerHostSnapshotParticipant(source, snapshotParticipant("test.bytes") { HostSnapshotRestore {} })
        val pause = source.store.requestPause()
        val invocation = async { source.invoke("run") }
        pause.awaitPaused()
        source.store.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(source)
        pause.resume()
        invocation.await()
        val target = Instance(snapshotStore(), module, ResolvedImports())
        target.store.registerHostSnapshotParticipant(
            target,
            snapshotParticipant("test.bytes") { HostSnapshotRestore { encoded.fill(0) } },
        )
        KwasmSnapshot.restore(encoded, target)
        assertTrue(encoded.all { it == 0.toByte() })
        assertEquals(72, target.memories.single().loadByte(12))
        target.resume()
    }

    @Test
    fun multipleMemoriesKeepTheirWireLayoutAndExactEncodingLimits(): Unit = runBlocking {
        val module = Module.decode(
            WatComposer.compose(
                """(module (memory 1 2) (memory 0 1) (memory 1 1)
                    (func (export "run") (result i32) i32.const 77))""",
            ),
        )
        val store = snapshotStore()
        val instance = Instance(store, module, ResolvedImports())
        val first = instance.memories[0].borrowBytes()
        val third = instance.memories[2].borrowBytes()
        first[0] = 17
        first[first.lastIndex] = 18
        third[0] = 19
        third[third.lastIndex] = 20
        val pause = store.requestPause()
        val invocation = async { instance.invoke("run") }
        pause.awaitPaused()
        store.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(instance)
        // Supplying hooks selects the detached path even with no externrefs.
        assertContentEquals(encoded, KwasmSnapshot.capture(instance, integerHooks()))
        val detached = store.captureSnapshotState(instance)
        val payload = sectionPayloadOffset(encoded, 2)
        val size = 4 + 8 * 3 + first.size + third.size
        assertEquals(size.toLong(), littleU64(encoded, payload - 8))
        assertEquals(first.size.toLong(), littleU64(encoded, payload + 4))
        val firstStart = payload + 12
        val firstEnd = firstStart + first.size
        assertContentEquals(first, encoded.copyOfRange(firstStart, firstEnd))
        assertEquals(0L, littleU64(encoded, firstEnd))
        assertEquals(third.size.toLong(), littleU64(encoded, firstEnd + 8))
        assertContentEquals(third, encoded.copyOfRange(firstEnd + 16, payload + size))
        assertEquals(payload + size + 12, sectionPayloadOffset(encoded, 3))

        val exact = SnapshotLimits(
            maxSnapshotBytes = encoded.size,
            maxSections = KwasmSnapshot.inspect(encoded).sectionCount,
            maxSectionBytes = size,
            maxTotalMemoryBytes = first.size.toLong() + third.size,
        )
        assertContentEquals(encoded, KwasmSnapshot.capture(instance, limits = exact))
        for (limit in listOf(
            exact.copy(maxSnapshotBytes = encoded.size - 1),
            exact.copy(maxSectionBytes = size - 1),
            exact.copy(maxTotalMemoryBytes = exact.maxTotalMemoryBytes - 1),
            exact.copy(maxMemories = 2),
            exact.copy(maxSnapshotBytes = size),
            exact.copy(maxSections = exact.maxSections - 1),
        )) {
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(instance, limits = limit) }
            assertFailsWith<SnapshotFormatException> {
                KwasmSnapshot.restore(encoded, module, snapshotStore(), limits = limit)
            }
        }
        first.fill(0)
        third.fill(0)
        assertEquals(17, detached.instance.memories.first().bytes().first().toInt())
        assertEquals(20, detached.instance.memories.last().bytes().last().toInt())
        pause.resume()
        assertEquals(listOf(Value.I32(77)), invocation.await())
        val restored = KwasmSnapshot.restore(encoded, module, snapshotStore(), limits = exact)
        encoded.fill(0)
        assertEquals(17, restored.memories[0].loadByte(0))
        assertEquals(18, restored.memories[0].loadByte(first.lastIndex.toLong()))
        assertEquals(0, restored.memories[1].byteSize)
        assertEquals(19, restored.memories[2].loadByte(0))
        assertEquals(20, restored.memories[2].loadByte(third.lastIndex.toLong()))
        assertEquals(listOf(Value.I32(77)), restored.resume())
    }

    @Test
    fun importedMemoryIsDetachedBeforeTheEncoderCanReadIt(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module (import "host" "memory" (memory 1 2))
              (func (export "run") (result i32) memory.size))
        """.trimIndent()))
        val store = snapshotStore()
        val type = MemoryType(Limits(1uL, 2uL))
        val memory = MemoryInstance(type)
        val instance = Instance(store, module, ResolvedImports(memories = listOf(memory)))
        memory.borrowBytes()[0] = 77
        val pause = store.requestPause()
        val invocation = async { instance.invoke("run") }
        pause.awaitPaused()
        store.awaitSnapshotCapturable()
        val expected = KwasmSnapshot.capture(instance)
        val encoded = store.encodeSnapshotState(instance, hooks = null, beforeCopy = {}) { state, direct ->
            assertEquals(null, direct)
            memory.borrowBytes()[0] = 42
            assertEquals(1, memory.grow(1))
            SnapshotBinary.encode(instance, store, state, hooks = null, limits = SnapshotLimits())
        }
        assertContentEquals(expected, encoded)
        pause.resume()
        assertEquals(listOf(Value.I32(2)), invocation.await())

        val target = MemoryInstance(type)
        val restored = Instance(snapshotStore(), module, ResolvedImports(memories = listOf(target)))
        KwasmSnapshot.restore(encoded, restored)
        assertEquals(77, target.loadByte(0))
        assertEquals(listOf(Value.I32(1)), restored.resume())
    }

    @Test
    fun aHostCallbackCannotChangeTheMemoryAlreadyCaptured(): Unit = runBlocking {
        val module = Module.decode(
            WatComposer.compose("""(module (memory 1 2) (func (export "run") (result i32) memory.size))"""),
        )
        val store = snapshotStore()
        val instance = Instance(store, module, ResolvedImports())
        val memory = instance.memories.single()
        memory.borrowBytes()[0] = 77
        val participant = object : InstanceScopedHostSnapshotParticipant {
            override val id = "test.mutate"
            override fun capture(instance: Instance, hooks: HostSnapshotHooks?): ByteArray {
                memory.borrowBytes()[0] = 42
                assertEquals(1, memory.grow(1))
                return byteArrayOf(1)
            }

            override fun prepareRestore(
                payload: ByteArray,
                instance: Instance,
                hooks: HostSnapshotHooks?,
            ) = HostSnapshotRestore {}
        }
        store.registerHostSnapshotParticipant(instance, participant)
        val pause = store.requestPause()
        val invocation = async { instance.invoke("run") }
        pause.awaitPaused()
        store.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(instance)
        pause.resume()
        assertEquals(listOf(Value.I32(2)), invocation.await())
        assertEquals(42, memory.loadByte(0))

        val restored = Instance(snapshotStore(), module, ResolvedImports())
        restored.store.registerHostSnapshotParticipant(restored, participant)
        KwasmSnapshot.restore(encoded, restored)
        assertEquals(77, restored.memories.single().loadByte(0))
        assertEquals(listOf(Value.I32(1)), restored.resume())
    }

    @Test
    fun restoringGrownMemoryReplacesExistingViewsAndKeepsRestoresIndependent(): Unit = runBlocking {
        val module = Module.decode(
            WatComposer.compose(
                """(module (memory 1 3) (func (export "run") (result i32) memory.size))""",
            ),
        )
        val store = snapshotStore()
        val instance = Instance(store, module, ResolvedImports())
        val source = instance.memories.single()
        assertEquals(1, source.grow(1))
        val last = source.byteSize - 1
        source.storeByte(last.toLong(), 91)
        val pause = store.requestPause()
        val invocation = async { instance.invoke("run") }
        pause.awaitPaused()
        store.awaitSnapshotCapturable()
        val bytes = KwasmSnapshot.capture(instance)
        pause.resume()
        assertEquals(listOf(Value.I32(2)), invocation.await())
        source.storeByte(last.toLong(), 0)

        val target = Instance(snapshotStore(), module, ResolvedImports())
        val memory = target.memories.single()
        assertEquals(1, memory.grow(1))
        val oldView = memory.borrowBytes()
        oldView[last] = 23
        KwasmSnapshot.restore(bytes, target)
        val fresh = KwasmSnapshot.restore(bytes, module, snapshotStore())
        bytes.fill(0)
        assertEquals(23, oldView[last].toInt())
        oldView.fill(0)
        assertEquals(91, memory.loadByte(last.toLong()))
        memory.storeByte(last.toLong(), 0)
        assertEquals(91, fresh.memories.single().loadByte(last.toLong()))
        assertEquals(listOf(Value.I32(2)), target.resume())
        assertEquals(listOf(Value.I32(2)), fresh.resume())
    }

    @Test
    fun hostileLengthsCountsAndTruncationFailBeforeAllocation(): Unit = runBlocking {
        val module = Module.decode(suspendModuleBytes())
        val encoded = capture(module)

        val badMagic = encoded.copyOf().also { it[0] = 0 }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.inspect(badMagic) }

        val truncated = encoded.copyOf(encoded.size - 1)
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.inspect(truncated) }

        val hugeFirstSection = encoded.copyOf()
        val firstSectionLengthOffset = headerSize(hugeFirstSection) + 4
        repeat(8) { hugeFirstSection[firstSectionLengthOffset + it] = 0xFF.toByte() }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.inspect(hugeFirstSection) }

        val hugeMemoryCount = encoded.copyOf()
        val memoryPayload = sectionPayloadOffset(hugeMemoryCount, 2)
        hugeMemoryCount[memoryPayload] = 0xFF.toByte()
        hugeMemoryCount[memoryPayload + 1] = 0xFF.toByte()
        hugeMemoryCount[memoryPayload + 2] = 0xFF.toByte()
        hugeMemoryCount[memoryPayload + 3] = 0x7F
        assertFailsWith<SnapshotFormatException> {
            KwasmSnapshot.restore(
                hugeMemoryCount,
                Instance(snapshotStore(), module, noOpImports()),
                integerHooks(),
            )
        }
    }

    @Test
    fun gcCyclesExceptionsAndArbitraryHostRefsRoundTrip(): Unit = runBlocking {
        val module = Module.decode(graphModuleBytes())
        val sourceStore = snapshotStore()
        val source = Instance(sourceStore, module, ResolvedImports())
        val structFields = GcStructFields(module.types[0] as StructType)
        val arrayElements = GcArrayElements((module.types[1] as ArrayType).field.storage, 1)
        val struct = StructObject(source, 0, structFields)
        val array = ArrayObject(source, 1, arrayElements)
        structFields[0] = Value.Ref.Gc(array)
        arrayElements[0] = Value.Ref.Gc(struct)
        val exception = GuestException(
            source.tags.single(),
            listOf(Value.Ref.Gc(struct)),
            tagIndex = 0,
        )
        val sourceHost = HostToken("source")
        val restoredHost = HostToken("restored")
        var externalizeCalls = 0
        var rehydrateCalls = 0
        val hooks = object : SnapshotHooks {
            override fun externalizeExternRef(handle: Int): ByteArray? = null
            override fun rehydrateExternRef(key: ByteArray): Int? = null

            override fun externalizeHostExternRef(value: Any): ByteArray? {
                externalizeCalls++
                return if (value === sourceHost || value === restoredHost) {
                    byteArrayOf(0x47)
                } else {
                    null
                }
            }

            override fun rehydrateHostExternRef(key: ByteArray): Any? {
                rehydrateCalls++
                return if (key.contentEquals(byteArrayOf(0x47))) restoredHost else null
            }
        }
        val state = graphState(
            source,
            listOf(
                Value.Ref.Gc(struct),
                Value.Ref.Gc(array),
                Value.Ref.Exn(exception),
                Value.Ref.Host(sourceHost),
                Value.Ref.AnyExtern(Value.Ref.Host(sourceHost)),
            ),
        )

        val encoded = SnapshotBinary.encode(
            source,
            sourceStore,
            state,
            hooks,
            SnapshotLimits(),
            preCapturedHostStates = emptyList(),
        )
        assertEquals(1, externalizeCalls, "a repeated host identity is externalized once")
        assertFailsWith<SnapshotStateException> {
            SnapshotBinary.encode(
                source,
                sourceStore,
                state,
                hooks,
                SnapshotLimits(maxHeapObjects = 2),
                preCapturedHostStates = emptyList(),
            )
        }
        assertFailsWith<SnapshotStateException> {
            SnapshotBinary.encode(
                source,
                sourceStore,
                state,
                hooks,
                SnapshotLimits(maxHeapValues = 2),
                preCapturedHostStates = emptyList(),
            )
        }
        assertFailsWith<SnapshotStateException> {
            SnapshotBinary.encode(
                source,
                sourceStore,
                state,
                hooks,
                SnapshotLimits(maxReferenceNesting = 0),
                preCapturedHostStates = emptyList(),
            )
        }
        assertFailsWith<SnapshotFormatException> {
            SnapshotBinary.decode(
                encoded,
                hooks,
                SnapshotLimits(maxHeapObjects = 2),
            )
        }
        assertFailsWith<SnapshotFormatException> {
            SnapshotBinary.decode(
                encoded,
                hooks,
                SnapshotLimits(maxReferenceNesting = 0),
                module = module,
            )
        }

        val targetStore = snapshotStore()
        val target = Instance(targetStore, module, ResolvedImports())
        val rehydrateCallsBeforeRestore = rehydrateCalls
        KwasmSnapshot.restore(encoded, target, hooks)
        assertEquals(
            rehydrateCallsBeforeRestore + 1,
            rehydrateCalls,
            "a repeated host key is rehydrated once per decode",
        )

        val restoredStruct = (target.globals[0].value as Value.Ref.Gc).value as StructObject
        val restoredArray = (target.globals[1].value as Value.Ref.Gc).value as ArrayObject
        val restoredException =
            (target.globals[2].value as Value.Ref.Exn).value ?: error("missing exception")
        val rawHost = (target.globals[3].value as Value.Ref.Host).value
        val convertedHost =
            ((target.globals[4].value as Value.Ref.AnyExtern).external as Value.Ref.Host).value

        assertTrue(restoredStruct.belongsTo(target))
        assertTrue(restoredArray.belongsTo(target))
        assertSame(restoredArray, (restoredStruct.fields.single() as Value.Ref.Gc).value)
        assertSame(restoredStruct, (restoredArray.elements.single() as Value.Ref.Gc).value)
        assertSame(target.tags.single(), restoredException.tag)
        assertEquals(0, restoredException.tagIndex)
        assertSame(
            restoredStruct,
            (restoredException.arguments.single() as Value.Ref.Gc).value,
        )
        assertSame(restoredHost, rawHost)
        assertSame(restoredHost, convertedHost)
        assertContentEquals(
            encoded,
            KwasmSnapshot.capture(target, hooks),
            "the restored cyclic graph re-encodes deterministically",
        )
    }

    @Test
    fun directI31ReferencesMustBeCanonicalBeforeRestore() {
        val module = Module.decode(graphModuleBytes())
        val source = Instance(snapshotStore(), module, ResolvedImports())
        val globals = listOf(Value.NULL_GC, Value.NULL_GC, Value.NULL_EXN, Value.NULL_EXTERN)
        for (integer in listOf(-0x4000_0000, -1, 0, 0x3fff_ffff)) {
            val value = Value.Ref.I31(integer)
            val bytes = SnapshotBinary.encode(
                source, source.store, graphState(source, globals + value), null, SnapshotLimits(),
                preCapturedHostStates = emptyList(),
            )
            val restored = KwasmSnapshot.restore(bytes, module, snapshotStore())
            assertEquals(value, restored.globals[4].value)
            val tag = sectionPayloadOffset(bytes, 4) + 4 + 4 * 2
            assertEquals(7, bytes[tag].toInt())
            // Flip the sign extension while preserving the original 31 bits.
            bytes[tag + 4] = (bytes[tag + 4].toInt() xor 0x80).toByte()
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(bytes, module, snapshotStore()) }
        }
    }

    @Test
    fun externalizedGuestReferencesRemainPartOfTheGraphWithoutHostHooks() {
        val module = Module.decode(graphModuleBytes())
        val source = Instance(snapshotStore(), module, ResolvedImports())
        val reference = Value.Ref.Gc(StructObject(source, 0, GcStructFields(module.types[0] as StructType).apply {
            this[0] = Value.NULL_GC
        }))

        fun encode(box: Value.Ref, alias: Value.Ref = Value.NULL_GC): ByteArray = SnapshotBinary.encode(
            source,
            source.store,
            graphState(source, listOf(Value.NULL_GC, Value.NULL_GC, Value.NULL_EXN, box, alias)),
            null,
            SnapshotLimits(),
            preCapturedHostStates = emptyList(),
        )

        // With no other root the externalized value must still keep the object alive.
        for (alias in listOf(Value.NULL_GC, reference)) {
            val encoded = encode(reference.externalizeAny(), alias)
            val restored = KwasmSnapshot.restore(encoded, module, snapshotStore())
            val guest = (restored.globals[3].value as Value.Ref.Host).externalizedGuestOrNull() as Value.Ref.Gc
            assertTrue(guest.value!!.belongsTo(restored))
            assertFalse(guest.value === reference.value)
            if (alias == reference) assertSame(guest.value, (restored.globals[4].value as Value.Ref.Gc).value)

            // Feature flags start at byte 10. Readers must reject a missing bit 9 and invalid graph ids.
            val noFlag = encoded.copyOf().apply { this[11] = (this[11].toInt() and 0xfd).toByte() }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(noFlag, module, snapshotStore()) }
            val tag = sectionPayloadOffset(encoded, 4) + 4 + 3 * 2
            assertEquals(13, encoded[tag].toInt())
            val invalidId = encoded.copyOf().apply { this[tag + 1] = 17 }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(invalidId, module, snapshotStore()) }
        }

        val integer = Value.Ref.I31(-1)
        val encoded = encode(integer.externalizeAny())
        val restored = KwasmSnapshot.restore(encoded, module, snapshotStore())
        assertEquals(integer, (restored.globals[3].value as Value.Ref.Host).externalizedGuestOrNull())
        val tag = sectionPayloadOffset(encoded, 4) + 4 + 3 * 2
        assertEquals(12, encoded[tag].toInt())
        val tooLarge = encoded.copyOf().apply { this[tag + 4] = 0x7f }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(tooLarge, module, snapshotStore()) }

        // Host-wrapped guest values still need hooks when the runtime did not create the box.
        assertFailsWith<SnapshotStateException> { encode(Value.Ref.Host(reference)) }
    }

    @Test
    fun arbitraryHostRefsNeedPortableHooks(): Unit = runBlocking {
        val module = Module.decode(graphModuleBytes())
        val sourceStore = snapshotStore()
        val source = Instance(sourceStore, module, ResolvedImports())
        val state = graphState(
            source,
            listOf(
                Value.NULL_GC,
                Value.NULL_GC,
                Value.NULL_EXN,
                Value.Ref.Host(HostToken("unhandled")),
                Value.NULL_GC,
            ),
        )

        val failure = assertFailsWith<SnapshotStateException> {
            SnapshotBinary.encode(
                source,
                sourceStore,
                state,
                null,
                SnapshotLimits(),
                preCapturedHostStates = emptyList(),
            )
        }
        assertTrue(failure.message.orEmpty().contains("global 3"))
        assertTrue(failure.message.orEmpty().contains("SnapshotHooks"))
    }

    @Test
    fun unrelatedPathsKindsAndAritiesAreRejectedBeforeTargetMutation(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "host" "pause" (func))
              (memory 1)
              (func (export "run")
                (block (block (call 0)))
                (block (block (nop)))))
        """.trimIndent()))
        val bytes = capture(module)
        // One frame without locals. Each control has a 28-byte header and
        // twelve bytes per path step in format 2.
        val root = sectionPayloadOffset(bytes, 6) + 20
        val block = root + 28
        val nested = block + 28 + 12
        val store = snapshotStore()
        val target = Instance(store, module, noOpImports())
        val memory = target.memories.single()
        memory.borrowBytes()[0] = 77
        for ((offset, value) in listOf(
            root + 16 to 1, // wrong result arity
            block to RuntimeControlKind.TryTable.ordinal,
            block + 12 to 1, // wrong parameter count
            nested + 20 to 1, // wrong label arity
            root + 4 to 2, // valid pc but inconsistent with the active child
        )) {
            val changed = bytes.copyOf().also { it[offset] = value.toByte() }
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(changed, target) }
            assertEquals(StoreStatus.Idle, store.status.value)
            assertEquals(77, memory.loadByte(0))
        }
        // Both outer blocks have a nested block, but their routes cannot
        // be spliced together.
        val spliced = bytes.copyOf().also { it[nested + 28] = 1 }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(spliced, target) }
        assertEquals(StoreStatus.Idle, store.status.value)
        assertEquals(77, memory.loadByte(0))
        KwasmSnapshot.restore(bytes, target)
        assertEquals(0, memory.loadByte(0))
        assertEquals(emptyList(), target.resume())
    }

    @Test
    fun deeplyNestedActiveBodiesKeepTheSameRouteAcrossRestore(): Unit = runBlocking {
        val depth = 384
        val module = Module.decode(WatComposer.compose(
            "(module (import \"host\" \"pause\" (func)) (func (export \"run\") (result i32) " +
                "(block ".repeat(depth) + "(call 0)" + ")".repeat(depth) + " i32.const 77))",
        ))
        val encoded = capture(module)
        val restored = KwasmSnapshot.restore(
            encoded, module, snapshotStore(), noOpImports(),
            limits = SnapshotLimits(maxControlsPerFrame = depth + 1, maxBodyPathDepth = depth),
        )
        assertContentEquals(encoded, KwasmSnapshot.capture(restored, integerHooks()))
        assertEquals(listOf(Value.I32(77)), restored.resume())
        assertFailsWith<SnapshotFormatException> {
            KwasmSnapshot.restore(
                encoded, module, snapshotStore(), noOpImports(),
                limits = SnapshotLimits(maxBodyPathDepth = depth - 1),
            )
        }
    }

    @Test
    fun suspendingInTryTableRestoresTheHandlerAndExceptionPayload(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "host" "pause" (func))
              (tag (param i32))
              (func (export "run") (result i32)
                (block (result i32)
                  (try_table (catch 0 0)
                    (block (call 0))
                    (throw 0 (i32.const 77)))
                  unreachable)))
        """.trimIndent()))
        assertEquals(listOf(Value.I32(77)), restoreAtHostCall(module).resume())
    }

    @Test
    fun suspendingInsideALegacyTryCanStillEnterItsCatch(): Unit = runBlocking {
        val module = Module.decode(legacyTryModuleBytes(byteArrayOf(
            0x06, 0x40, // try
            0x10, 0x00, // call pause
            0x41, 0x2A, 0x08, 0x00, // throw tag 0 with 42
            0x07, 0x00, 0x1A, // catch tag 0 and drop its payload
            0x0B,
        )))
        assertEquals(emptyList(), restoreAtHostCall(module).resume())
    }

    private suspend fun restoreAtHostCall(module: Module): Instance =
        KwasmSnapshot.restore(
            capture(module),
            module,
            snapshotStore(),
            noOpImports(),
        )

    @Test
    fun caughtLegacyExceptionSurvivesSuspendRestoreAndRethrow(): Unit = runBlocking {
        val module = Module.decode(suspendInCatchModuleBytes())
        val release = CompletableDeferred<Unit>()
        val sourceStore = snapshotStore()
        val source = Instance(
            sourceStore,
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) {
                        release.await()
                        emptyList()
                    },
                ),
            ),
        )
        val invocation = async { source.invoke("run") }
        sourceStore.status.first { it == StoreStatus.InHostImport }
        sourceStore.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(source)
        invocation.cancelAndJoin()

        val targetStore = snapshotStore()
        val target = KwasmSnapshot.restore(
            encoded,
            module,
            targetStore,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) { emptyList() },
                ),
            ),
        )
        val failure = try {
            target.resume()
            error("expected the restored rethrow to escape")
        } catch (failure: UncaughtWasmException) {
            failure
        }
        assertSame(target.tags.single(), failure.exception.tag)
        assertEquals(0, failure.exception.tagIndex)
        assertEquals(listOf(Value.I32(42)), failure.exception.arguments)
    }

    @Test
    fun sha256MatchesPublishedTestVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            snapshotSha256("abc".encodeToByteArray()).hex(),
        )
    }

    private suspend fun assertPauseSnapshotMatchesUninterrupted(
        wat: String,
        checkpointInterval: Int,
        pauseAtCheckpoint: Int,
        fuelEnabled: Boolean = false,
        initialFuel: Long = 0,
    ): Unit = coroutineScope {
        val module = Module.decode(WatComposer.compose(wat))
        val baselineStore = Store(
            StoreConfig(
                canonicalizeNaNs = true,
                checkpointInterval = checkpointInterval,
                fuelEnabled = fuelEnabled,
                initialFuel = initialFuel,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ),
        )
        val baseline = Instance(baselineStore, module, ResolvedImports())
        val baselineResult = baseline.invoke("run")

        val pauseListener = PauseAtCheckpoint(pauseAtCheckpoint)
        val sourceStore = Store(
            StoreConfig(
                canonicalizeNaNs = true,
                checkpointInterval = checkpointInterval,
                fuelEnabled = fuelEnabled,
                initialFuel = initialFuel,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
                listener = pauseListener,
            ),
        )
        val source = Instance(sourceStore, module, ResolvedImports())
        val invocation = async { source.invoke("run") }
        val pause = pauseListener.pause.await()
        pause.awaitPaused()
        sourceStore.awaitSnapshotCapturable()
        assertEquals(StoreStatus.Paused, sourceStore.status.value)
        val encoded = KwasmSnapshot.capture(source)
        invocation.cancelAndJoin()

        val restoredStore = Store(
            StoreConfig(
                canonicalizeNaNs = true,
                checkpointInterval = checkpointInterval,
                fuelEnabled = fuelEnabled,
                initialFuel = initialFuel,
                fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
            ),
        )
        val restored = KwasmSnapshot.restore(
            encoded,
            module,
            restoredStore,
            ResolvedImports(),
        )

        assertEquals(baselineResult, restored.resume())
        assertEquals(
            baseline.globals.map { it.value },
            restored.globals.map { it.value },
        )
        assertEquals(baselineStore.fuel, restoredStore.fuel)
    }

    private suspend fun capture(module: Module): ByteArray {
        val release = CompletableDeferred<Unit>()
        val store = snapshotStore()
        val instance = Instance(
            store,
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) {
                        release.await()
                        emptyList()
                    },
                ),
            ),
        )
        val invocation = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.currentCoroutineContext(),
        ).async { instance.invoke("run") }
        store.status.first { it == StoreStatus.InHostImport }
        store.awaitSnapshotCapturable()
        val encoded = KwasmSnapshot.capture(instance, integerHooks())
        invocation.cancelAndJoin()
        return encoded
    }

    private class PauseAtCheckpoint(
        private val target: Int,
    ) : ExecutionListener {
        val pause: CompletableDeferred<PauseHandle> = CompletableDeferred()
        private var seen: Int = 0

        override fun onCheckpoint(
            store: Store,
            functionIndex: Int?,
            instructionIndex: Int?,
        ) {
            seen++
            if (seen == target) {
                pause.complete(store.requestPause())
            }
        }
    }

    private fun straightLineModuleWat(): String =
        """
        (module
          (global ${'$'}state (export "state") (mut i32) (i32.const 0))
          (func (export "run") (result i32)
            i32.const 40
            i32.const 2
            i32.add
            global.set ${'$'}state
            global.get ${'$'}state))
        """.trimIndent()

    private fun callModuleWat(): String =
        """
        (module
          (global ${'$'}state (export "state") (mut i32) (i32.const 0))
          (func ${'$'}increment (param i32) (result i32)
            local.get 0
            i32.const 1
            i32.add)
          (func (export "run") (result i32)
            i32.const 41
            call ${'$'}increment
            global.set ${'$'}state
            global.get ${'$'}state))
        """.trimIndent()

    private fun loopModuleWat(): String =
        """
        (module
          (global ${'$'}state (export "state") (mut i32) (i32.const 0))
          (func (export "run") (result i32)
            (loop
              global.get ${'$'}state
              i32.const 1
              i32.add
              global.set ${'$'}state
              global.get ${'$'}state
              i32.const 3
              i32.lt_s
              br_if 0)
            global.get ${'$'}state))
        """.trimIndent()

    private fun snapshotStore(maxFrames: Int = 65_536): Store =
        Store(
            StoreConfig(
                limits = ExecutionLimits(maxFrames = maxFrames),
                canonicalizeNaNs = true,
            ),
        )

    private fun noOpImports(): ResolvedImports =
        ResolvedImports(
            functions = listOf(
                HostImport(FuncType(emptyList(), emptyList())) { emptyList() },
            ),
        )

    private fun graphState(instance: Instance, globals: List<Value>): RuntimeStoreSnapshot =
        RuntimeStoreSnapshot(
            instance = RuntimeInstanceSnapshot(
                memories = emptyList(),
                tables = emptyList(),
                globals = globals,
                elementSegmentsDropped = emptyList(),
                dataSegments = emptyList(),
            ),
            valueStack = emptyList(),
            frames = emptyList(),
            pendingImport = null,
            fuel = 0,
            instructionsUntilCheckpoint = 0,
        )

    private fun integerHooks(): SnapshotHooks = object : SnapshotHooks {
        override fun externalizeExternRef(handle: Int): ByteArray =
            byteArrayOf(
                handle.toByte(),
                (handle ushr 8).toByte(),
                (handle ushr 16).toByte(),
                (handle ushr 24).toByte(),
            )

        override fun rehydrateExternRef(key: ByteArray): Int {
            if (key.size != 4) return -1
            return (key[0].toInt() and 0xFF) or
                ((key[1].toInt() and 0xFF) shl 8) or
                ((key[2].toInt() and 0xFF) shl 16) or
                ((key[3].toInt() and 0xFF) shl 24)
        }
    }

    private fun ByteArray.hex(): String {
        val alphabet = "0123456789abcdef"
        return buildString(size * 2) {
            this@hex.forEach { byte ->
                val value = byte.toInt() and 0xFF
                append(alphabet[value ushr 4])
                append(alphabet[value and 15])
            }
        }
    }

    private fun suspendModuleBytes(): ByteArray = byteArrayOf(
        0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
        // type: () -> ()
        0x01, 0x04, 0x01, 0x60, 0x00, 0x00,
        // import host.pause as function 0
        0x02, 0x0E, 0x01,
        0x04, 0x68, 0x6F, 0x73, 0x74,
        0x05, 0x70, 0x61, 0x75, 0x73, 0x65,
        0x00, 0x00,
        // one local function of type 0
        0x03, 0x02, 0x01, 0x00,
        // externref table, minimum 1
        0x04, 0x04, 0x01, 0x6F, 0x00, 0x01,
        // memory, minimum 1 page
        0x05, 0x03, 0x01, 0x00, 0x01,
        // mutable externref global and mutable f32 global with a non-canonical NaN
        0x06, 0x0E, 0x02,
        0x6F, 0x01, 0xD0.toByte(), 0x6F, 0x0B,
        0x7D, 0x01, 0x43, 0x45, 0x23, 0xA1.toByte(), 0x7F, 0x0B,
        // export local function (absolute index 1) as run
        0x07, 0x07, 0x01, 0x03, 0x72, 0x75, 0x6E, 0x00, 0x01,
        // body: call import 0
        0x0A, 0x06, 0x01, 0x04, 0x00, 0x10, 0x00, 0x0B,
    )

    private fun snapshotParticipant(
        id: String,
        capture: () -> ByteArray = { byteArrayOf(1, 2, 3) },
        prepare: (ByteArray) -> HostSnapshotRestore,
    ): InstanceScopedHostSnapshotParticipant =
        object : InstanceScopedHostSnapshotParticipant {
            override val id: String = id

            override fun capture(
                instance: Instance,
                hooks: HostSnapshotHooks?,
            ): ByteArray = capture()

            override fun prepareRestore(
                payload: ByteArray,
                instance: Instance,
                hooks: HostSnapshotHooks?,
            ): HostSnapshotRestore = prepare(payload)
        }

    private companion object {
        const val GOLDEN_SUSPENDED_SNAPSHOT_SHA256: String =
            "00e650c8fe9ee6a637d13ff55eb0b8018b950ee5f097607ad06d85203774b430"
    }

    /**
     * Types:
     *   rec { struct (field (mut arrayref))
     *         array  (field (mut structref)) }
     *   (func (param anyref))
     * One tag of the function type and mutable globals for both GC types,
     * exnref, externref, and anyref.
     */
    private fun graphModuleBytes(): ByteArray = byteArrayOf(
        0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
        // type section: one two-member recursive group plus the tag function type
        0x01, 0x0E, 0x02,
        0x4E, 0x02,
        0x5F, 0x01, 0x6A, 0x01,
        0x5E, 0x6B, 0x01,
        0x60, 0x01, 0x6E, 0x00,
        // tag section: tag 0 has type 2
        0x0D, 0x03, 0x01, 0x00, 0x02,
        // five mutable reference globals, all initialized to null
        0x06, 0x1A, 0x05,
        0x6B, 0x01, 0xD0.toByte(), 0x6B, 0x0B,
        0x6A, 0x01, 0xD0.toByte(), 0x6A, 0x0B,
        0x69, 0x01, 0xD0.toByte(), 0x69, 0x0B,
        0x6F, 0x01, 0xD0.toByte(), 0x6F, 0x0B,
        0x6E, 0x01, 0xD0.toByte(), 0x6E, 0x0B,
    )

    /** Throw, enter a legacy catch, suspend in a host call, then rethrow. */
    private fun suspendInCatchModuleBytes(): ByteArray = legacyTryModuleBytes(byteArrayOf(
        0x06, 0x40,
        0x41, 0x2A,
        0x08, 0x00,
        0x07, 0x00,
        0x10, 0x00,
        0x09, 0x00,
        0x0B,
    ))

    private fun legacyTryModuleBytes(instructions: ByteArray): ByteArray = byteArrayOf(
        0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00,
        // types: (i32)->(), ()->(), ()->()
        0x01, 0x0B, 0x03,
        0x60, 0x01, 0x7F, 0x00,
        0x60, 0x00, 0x00,
        0x60, 0x00, 0x00,
        // import host.pause as function 0, type 1
        0x02, 0x0E, 0x01,
        0x04, 0x68, 0x6F, 0x73, 0x74,
        0x05, 0x70, 0x61, 0x75, 0x73, 0x65,
        0x00, 0x01,
        // local function type 2
        0x03, 0x02, 0x01, 0x02,
        // one exception tag, type 0
        0x0D, 0x03, 0x01, 0x00, 0x00,
        // export local function 1 as run
        0x07, 0x07, 0x01, 0x03, 0x72, 0x75, 0x6E, 0x00, 0x01,
        // One function with no locals. The fixture lengths each fit a single byte.
        0x0A, (instructions.size + 4).toByte(), 0x01, (instructions.size + 2).toByte(), 0x00,
        *instructions, 0x0B,
    )

    private data class HostToken(val label: String)
}

private fun headerSize(bytes: ByteArray): Int {
    val versionLength = littleU16(bytes, 18)
    return 8 + 2 + 8 + 2 + versionLength + 32 + 2
}

internal fun sectionPayloadOffset(bytes: ByteArray, wantedId: Int): Int {
    var position = headerSize(bytes)
    val sectionCount = littleU16(bytes, position - 2)
    repeat(sectionCount) {
        val id = littleU16(bytes, position)
        val length = littleU64(bytes, position + 4).toInt()
        val payload = position + 12
        if (id == wantedId) return payload
        position = payload + length
    }
    error("missing section $wantedId")
}

private fun littleU16(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun littleU64(bytes: ByteArray, offset: Int): Long {
    var value = 0L
    repeat(8) { index ->
        value = value or ((bytes[offset + index].toLong() and 0xFF) shl (index * 8))
    }
    return value
}

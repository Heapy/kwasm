package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.HostRestoreTarget
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstanceScopedHostSnapshotParticipant
import io.heapy.kwasm.binary.MemoryType.Companion.DEFAULT_PAGE_SIZE as PAGE_SIZE
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeInstanceSnapshot
import io.heapy.kwasm.RuntimeMemoryRun
import io.heapy.kwasm.RuntimeMemorySnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class LargeMemorySnapshotTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (memory i64 1)
          (memory 2)
          (func (export "run") (result i64 i64 i32)
            memory.size 0 i64.const 4294967293 i64.load 0 i32.const 65534 i32.load 1))
    """.trimIndent()))
    private val four = 1L shl 32
    private val logical = four + 4 * PAGE_SIZE
    private val limits = SnapshotLimits(maxTotalMemoryBytes = logical)
    private fun store() = Store(StoreConfig(
        canonicalizeNaNs = true,
        limits = ExecutionLimits(maxMemoryBytes = logical + PAGE_SIZE),
    ))

    private suspend fun parked(test: suspend (Instance) -> Unit): Unit = withTimeout(10_000) {
        val source = Instance(store(), module, ResolvedImports())
        val pause = source.store.requestPause()
        val running = async { source.invoke("run") }
        try {
            pause.awaitPaused()
            source.store.awaitSnapshotCapturable()
            val large = source.memories[0]
            assertEquals(1L, large.grow(65_537))
            large.fill(0, large.byteSize, 0x5a)
            large.storeI64(four - 3, 0x0302_01aa_5506_0708L)
            source.memories[1].storeI32(65_534, 0x4433_2211)
            test(source)
        } finally {
            running.cancelAndJoin()
        }
    }

    private fun stream(instance: Instance, expected: ByteArray) {
        val actual = ByteArray(expected.size)
        var used = 0
        val written = KwasmSnapshot.captureTo(instance, limits = limits) { bytes, offset, length ->
            assertTrue(length in 1..PAGE_SIZE)
            bytes.copyInto(actual, used, offset, offset + length)
            used += length
        }
        assertEquals(expected.size.toLong(), written)
        assertEquals(expected.size, used)
        assertContentEquals(expected, actual)
    }

    @Test
    fun streamsCaptureAndBothRestorePathsAgreeOnTheSameBytes(): Unit = runBlocking {
        parked { source ->
            val memory = source.memories[0]
            val bytes = KwasmSnapshot.capture(source, limits = limits)
            assertTrue(bytes.size in 4 * PAGE_SIZE..4 * PAGE_SIZE + 1024)
            assertEquals(4L * 65_536, source.store.storageStats().memoryCapacityBytes)
            stream(source, bytes)
            val dst = ByteArray(bytes.size + 2) { -1 }
            assertEquals(bytes.size, KwasmSnapshot.captureInto(source, dst, 1, limits = limits))
            assertEquals((-1).toByte(), dst.first())
            assertEquals((-1).toByte(), dst.last())
            assertContentEquals(bytes, dst.copyOfRange(1, dst.lastIndex))
            val detached = source.store.captureSnapshotState(source)
            val runs = checkNotNull(detached.instance.memories.first().runs)
            assertEquals(4, runs.size)
            val original = checkNotNull(runs[1].data).bytes()
            memory.storeI64(four - 3, 4)
            assertContentEquals(original, checkNotNull(runs[1].data).bytes())
            memory.storeI64(four - 3, 0x0302_01aa_5506_0708L)
            // Split one uniform span and materialize an identical page.
            memory.fill(2L * PAGE_SIZE, PAGE_SIZE.toLong(), 0)
            memory.store(2L * PAGE_SIZE, ByteArray(PAGE_SIZE) { 0x5a })
            assertContentEquals(bytes, KwasmSnapshot.capture(source, limits = limits))
            val target = Instance(store(), module, ResolvedImports())
            val before = target.memories[0].borrowBytes()
            KwasmSnapshot.restore(bytes, target, limits = limits)
            before.fill(9)
            val fresh = KwasmSnapshot.restore(bytes, module, store(), limits = limits)
            stream(fresh, bytes)
            bytes.fill(0)
            val expected = listOf(Value.I64(65_538), Value.I64(0x0302_01aa_5506_0708L), Value.I32(0x4433_2211))
            for (guest in listOf(target, fresh)) {
                assertEquals(0x5a, guest.memories[0].loadByte(0))
                assertEquals(logical, guest.store.storageStats().memoryBytes)
                assertEquals(4L * 65_536, guest.store.storageStats().memoryCapacityBytes)
                assertEquals(expected, guest.resume())
                assertEquals(65_538L, guest.memories[0].grow(1))
                assertEquals(0, guest.memories[0].loadByte(four + 2L * PAGE_SIZE))
                assertEquals(-1L, guest.memories[0].grow(1))
                guest.memories[0].fill(0, four, 0)
            }
        }
    }

    @Test
    fun physicalLogicalAndRunLimitsPrecedeOutputAndFailedWritesReleaseTheGate(): Unit = runBlocking {
        parked { source ->
            val bytes = KwasmSnapshot.capture(source, limits = limits)
            val sectionSize = sectionPayloadOffset(bytes, 3) - 12L - sectionPayloadOffset(bytes, 2)
            val exact = limits.copy(maxMemoryRuns = 4, maxSectionBytes = sectionSize, maxSnapshotBytes = bytes.size.toLong())
            assertContentEquals(bytes, KwasmSnapshot.capture(source, limits = exact))
            var calls = 0
            for (short in listOf(
                exact.copy(maxSectionBytes = sectionSize - 1),
                exact.copy(maxSnapshotBytes = bytes.size.toLong() - 1),
                exact.copy(maxTotalMemoryBytes = logical - 1),
                exact.copy(maxMemoryRuns = 3),
            )) {
                assertFailsWith<SnapshotStateException> {
                    KwasmSnapshot.captureTo(source, limits = short) { _, _, _ -> calls++ }
                }
                assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(bytes, module, store(), limits = short) }
            }
            assertEquals(0, calls)
            assertFailsWith<IllegalStateException> {
                KwasmSnapshot.captureTo(source, limits = limits) { _, _, _ ->
                    if (++calls == 3) error("closed sink")
                }
            }
            assertEquals(3, calls)
            stream(source, bytes)
        }
    }

    @Test
    fun writerCountsMoreThanFourGiBOfRawPayloadWithoutOneHugeAllocation(): Unit = runBlocking {
        parked { source ->
            val detached = source.store.captureSnapshotState(source)
            val page = RuntimeMemorySnapshot(ByteArray(PAGE_SIZE) { it.toByte() })
            val runs = List(65_538) { RuntimeMemoryRun(it.toLong(), 1, 0, page) }
            val large = RuntimeMemorySnapshot.segmented(four + 2 * PAGE_SIZE, runs)
            val storage = RuntimeInstanceSnapshot(
                listOf(large, detached.instance.memories[1]), emptyList(), emptyList(), emptyList(), emptyList(),
            )
            val state = RuntimeStoreSnapshot(
                storage, detached.valueStack(), detached.frames, null, detached.fuel, detached.instructionsUntilCheckpoint,
            )
            val relaxed = limits.copy(maxSectionBytes = four * 2, maxSnapshotBytes = four * 2)
            var total = 0L
            var raw = 0
            val sink = SnapshotBinary.Destination(write = { bytes, offset, length ->
                check(length in 1..PAGE_SIZE)
                if (length == PAGE_SIZE && bytes[offset + 1] == 1.toByte()) raw++
                total += length
            })
            SnapshotBinary.encode(source, source.store, state, null, relaxed, emptyList(), destination = sink)
            assertEquals(65_538, raw)
            assertEquals(total, sink.written)
            assertTrue(total > logical + 17L * runs.size)
            assertFailsWith<SnapshotStateException> {
                SnapshotBinary.encode(source, source.store, state, null, relaxed, emptyList())
            }
        }
    }

    @Test
    fun seekableShortReadsReachSectionsBeyondFourGiBWithoutBufferingTheGap(): Unit = runBlocking {
        parked { source ->
            val bytes = KwasmSnapshot.capture(source, limits = limits)
            // Prepend an unknown 4 GiB section without allocating its contents.
            val start = sectionPayloadOffset(bytes, 1) - 12
            val prefix = bytes.copyOfRange(0, start) + ByteArray(12)
            prefix[start - 2]++
            prefix[start] = 100
            prefix[start + 8] = 1
            val shift = four + 12
            val size = bytes.size + shift
            val large = limits.copy(maxSnapshotBytes = size, maxSectionBytes = four)
            var copied = 0L
            val input = SnapshotSource(size) { position, buffer, offset, length ->
                check(length <= PAGE_SIZE)
                val count = minOf(997, length)
                if (position < prefix.size) {
                    val n = minOf(prefix.size - position.toInt(), count)
                    prefix.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
                    buffer.fill(0, offset + n, offset + count)
                } else if (position < shift + start) {
                    buffer.fill(0, offset, offset + count)
                } else {
                    val from = (position - shift).toInt()
                    bytes.copyInto(buffer, offset, from, from + count)
                }
                copied += count
                count
            }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.inspect(input, limits) }
            assertEquals(0L, copied)
            assertEquals(KwasmSnapshot.inspect(bytes, limits).sectionCount + 1, KwasmSnapshot.inspect(input, large).sectionCount)
            val fresh = KwasmSnapshot.restore(input, module, store(), limits = large)
            val target = Instance(store(), module, ResolvedImports())
            val short = SnapshotSource(size) { _, _, _, _ -> 0 }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(short, target, limits = large) }
            KwasmSnapshot.restore(input, target, limits = large)
            stream(fresh, bytes)
            stream(target, bytes)
            assertEquals(fresh.resume(), target.resume())
            assertTrue(copied < 4_000_000L)
        }
    }

    @Test
    fun participantsSeeTheFutureSizeOfEachMemoryBeforeCommit(): Unit = runBlocking {
        var committed = false
        val participant = object : InstanceScopedHostSnapshotParticipant {
            override val id = "storage"
            override fun capture(instance: Instance, hooks: HostSnapshotHooks?) = ByteArray(PAGE_SIZE + 1) { 11 }
            override fun prepareRestore(
                payload: ByteArray,
                target: HostRestoreTarget,
                hooks: HostSnapshotHooks?,
            ): HostSnapshotRestore {
                assertEquals(four + 2 * PAGE_SIZE, target.memoryByteSize(0))
                assertEquals(2L * PAGE_SIZE, target.memoryByteSize(1))
                assertEquals(PAGE_SIZE.toLong(), target.instance.memories[0].byteSize)
                assertEquals(PAGE_SIZE + 1, payload.size)
                assertTrue(payload.all { it.toInt() == 11 })
                return HostSnapshotRestore { committed = true }
            }
        }
        parked { source ->
            source.store.registerHostSnapshotParticipant(source, participant)
            val bytes = KwasmSnapshot.capture(source, limits = limits)
            stream(source, bytes)
            val target = Instance(store(), module, ResolvedImports())
            target.store.registerHostSnapshotParticipant(target, participant)
            KwasmSnapshot.restore(bytes, target, limits = limits)
            assertTrue(committed)
        }
    }

    @Test
    fun invalidRunsAndTruncatedPagesNeverReplaceLiveMemory(): Unit = runBlocking {
        parked { source ->
            val bytes = KwasmSnapshot.capture(source, limits = limits)
            val payload = sectionPayloadOffset(bytes, 2)
            val first = payload + 16
            val second = first + 17
            val target = Instance(store(), module, ResolvedImports())
            target.memories[0].storeByte(0, 7)
            fun reject(change: (ByteArray) -> Unit) {
                val bad = bytes.copyOf().also(change)
                assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(bad, target, limits = limits) }
                assertEquals(7, target.memories[0].loadByte(0))
                assertEquals(3L * 65_536, target.store.storageStats().memoryBytes)
            }
            reject { it[11] = (it[11].toInt() and 0xef).toByte() }
            reject { it[payload + 4] = 1 }
            reject { it.fill(-1, payload + 12, payload + 16) }
            reject { it.fill(-1, first, first + 8) }
            reject { it.fill(0, first + 8, first + 16) }
            reject { it.fill(0x7f, first + 8, first + 16) }
            reject { it[first + 16] = 0 }
            reject { it.fill(0, second, second + 8) }
            reject { it[second + 8] = 2 }
            reject { it[second + 16] = 1 }
            reject { it.fill(0x7f, second, second + 8) }
        }
    }
}

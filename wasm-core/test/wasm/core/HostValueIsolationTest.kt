package io.heapy.kwasm

import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class HostValueIsolationTest {
    @Test
    fun vectorGlobalsOwnTheirBytesOnWriteAndRead() {
        for (mutability in Mutability.entries) {
            val global = GlobalInstance(GlobalType(ValType.V128, mutability))
            val initial = vector(7)
            global.init(initial)
            initial.bytes.fill(11)
            assertEquals(vector(7), global.value)
            (global.value as Value.V128).bytes.fill(12)
            assertEquals(vector(7), global.value)
            if (mutability == Mutability.VAR) {
                val replacement = vector(8)
                global.set(replacement)
                replacement.bytes.fill(13)
                assertEquals(vector(8), global.value)
            }
        }
    }

    @Test
    fun vectorParametersAndResultsAreValuesEvenWhenAHostMutatesItsCopy(): Unit = runBlocking {
        val module = module {
            types += FuncType(listOf(ValType.V128), emptyList())
            types += FuncType(listOf(ValType.V128), listOf(ValType.V128))
            imports += Import("m", "observe", ImportDesc.Function(0))
            functions += Function(1, emptyList(), listOf(
                Instr.FcIndex(0x20, 0), Instr.Call(0), Instr.FcIndex(0x20, 0),
            ))
            exports += Export("run", ExportDesc.Function(1))
        }
        val host = HostImport(module.types[0] as FuncType) { args ->
            (args.single() as Value.V128).bytes.fill(8)
            emptyList()
        }
        val guest = Instance(Store(), module, ResolvedImports(functions = listOf(host)))
        val input = vector(3)
        val output = guest.invoke("run", listOf(input)).single() as Value.V128
        assertEquals(vector(3), output)
        output.bytes.fill(22)
        assertEquals(vector(3), input)
    }

    @Test
    fun malformedVectorsAreRejectedOnBothSidesOfAHostCall(): Unit = runBlocking {
        val bad = Value.V128(ByteArray(15))
        var calls = 0
        val guest = imported {
            calls++
            listOf(bad)
        }
        val argument = assertFailsWith<LinkException> { guest.invoke("host", listOf(bad, Value.I32(4))) }
        assertTrue("15 bytes" in argument.message.orEmpty())
        assertEquals(0, calls)
        val result = assertFailsWith<LinkException> { guest.invoke("host", inputs()) }
        assertTrue("15 bytes" in result.message.orEmpty())
        assertEquals(1, calls)
        assertEquals(StoreStatus.Idle, guest.store.status.value)
    }

    @Test
    fun pendingImportArgumentsSurviveMutationAndReplay(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val instance = imported { args ->
            (args[0] as Value.V128).bytes.fill(12)
            entered.complete(Unit)
            release.await()
            listOf(vector(7))
        }
        val source = inputs()
        val active = async { instance.invoke("host", source) }
        val captured = try {
            withTimeout(10_000) {
                entered.await()
                instance.store.awaitSnapshotCapturable()
            }
            val exposed = checkNotNull(instance.store.pendingImport).arguments
            (exposed[0] as Value.V128).bytes.fill(15)
            if (exposed is MutableList<Value>) {
                try {
                    exposed[1] = Value.I32(42)
                } catch (_: UnsupportedOperationException) {
                    // A read-only view is also safe.
                }
            }
            assertEquals(inputs(), checkNotNull(instance.store.pendingImport).arguments)
            assertEquals(inputs(), source)
            instance.store.captureSnapshotState(instance)
        } finally {
            release.complete(Unit)
        }
        assertEquals(listOf(vector(7)), active.await())
        assertEquals(inputs(), checkNotNull(captured.pendingImport).arguments())

        val replay = imported { args ->
            assertEquals(inputs(), args)
            listOf(args.first())
        }
        replay.store.restoreSnapshotState(replay, captured)
        (checkNotNull(replay.store.pendingImport).arguments.first() as Value.V128).bytes.fill(21)
        assertEquals(listOf(vector(3)), replay.resume())
    }

    @Test
    fun hostResultsCannotBeChangedByAListenerOrByTheReceivingGuest(): Unit = runBlocking {
        val result = vector(6)
        var finished = false
        val listener = object : ExecutionListener {
            override fun onCallFinished(instance: Instance, functionIndex: Int, results: List<Value>) {
                (results.single() as Value.V128).bytes.fill(10)
                finished = true
            }
        }
        val guest = imported(StoreConfig(listener = listener)) { listOf(result) }
        val output = guest.invoke("host", inputs()).single() as Value.V128
        assertTrue(finished)
        assertEquals(vector(6), output)
        output.bytes.fill(17)
        assertEquals(vector(6), result)
    }

    private fun vector(byte: Byte) = Value.V128(ByteArray(16) { byte })
    private fun inputs() = listOf(vector(3), Value.I32(4))

    private fun imported(config: StoreConfig = StoreConfig(), function: HostFunction): Instance {
        val type = FuncType(listOf(ValType.V128, ValType.I32), listOf(ValType.V128))
        val module = module {
            types += type
            imports += Import("m", "host", ImportDesc.Function(0))
            exports += Export("host", ExportDesc.Function(0))
        }
        return Instance(Store(config), module, ResolvedImports(functions = listOf(HostImport(type, function))))
    }

    private fun module(configure: ModuleBuilder.() -> Unit): Module =
        ModuleBuilder().apply(configure)
            .build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
            .also { ModuleValidator.validate(it, ModuleValidationLimits(allowInertV128Types = true)) }
}

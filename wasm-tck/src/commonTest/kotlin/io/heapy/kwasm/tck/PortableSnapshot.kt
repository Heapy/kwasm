package io.heapy.kwasm.tck

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.GlobalInstance
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

/**
 * This small deterministic guest is the only input to the transfer test. It keeps
 * the same struct alive through a global and an externalized table element.
 * A metered register loop reaches a host constant and exits to an enclosing
 * block. Its i64 result stays live during the import. Only the high word
 * contributes to the resumed result.
 */
private val portableModule = $$"""
    (module
      (type (struct (field i32)))
      (type (array (mut i16)))
      (import "host" "increment" (func (param i32) (result i32)))
      (import "host" "bias" (global $bias i32))
      (import "host" "left" (global $left (mut i32)))
      (import "host" "right" (global $right (mut i32)))
      (global $object (mut anyref) (ref.null any))
      (global $samples (ref 1) (array.new_fixed 1 3 (i32.const 0) (i32.const 0x80fe) (i32.const -1)))
      (table 1 externref)
      (func (param i32) (result i32) (local i32 i64)
        (local.set 1 (global.get $bias))
        (block (result i32)
          (block (result i64)
            i64.const 0
            (loop (param i64)
              i64.const 0x100000001 i64.add local.tee 2
              local.get 2 i32.wrap_i64 local.get 1 i32.ge_u br_if 1
              br 0)
            unreachable)
          (local.set 0 (call 0 (local.get 0)))
          i64.const 32 i64.shr_u i32.wrap_i64
          local.get 0 i32.add))
      (func (export "run") (result i32)
        (global.set $object (struct.new 0 (i32.const 31)))
        (table.set (i32.const 0) (extern.convert_any (global.get $object)))
        (global.set $left (i32.const 9))
        (global.set $right (call 1 (global.get $right)))
        (if (i32.ne (array.get_u 1 (global.get $samples) (i32.const 1)) (i32.const 0x80fe))
          (then unreachable))
        (if (i32.ne (array.get_s 1 (global.get $samples) (i32.const 2)) (i32.const -1))
          (then unreachable))
        (if (i32.eqz (ref.eq
          (ref.cast (ref 0) (global.get $object))
          (ref.cast (ref 0) (any.convert_extern (table.get (i32.const 0))))))
          (then unreachable))
        (i32.add (global.get $left) (struct.get 0 0 (ref.cast (ref 0) (global.get $object))))))
""".trimIndent()

private fun storeForTransfer() = Store(StoreConfig(
    canonicalizeNaNs = true,
    fuelEnabled = true,
    limits = ExecutionLimits(maxGcHeapBytes = 46, maxMemoryPages = 0, maxTableElements = 1),
))

private fun transferImports(park: Boolean = false, bias: Int = 5, shared: Boolean = true): ResolvedImports {
    val constant = GlobalInstance(GlobalType(ValType.I32, Mutability.CONST)).apply { init(Value.I32(bias)) }
    fun cell() = GlobalInstance(GlobalType(ValType.I32, Mutability.VAR)).apply { set(Value.I32(0)) }
    val left = cell()
    val type = FuncType(listOf(ValType.I32), listOf(ValType.I32))
    return ResolvedImports(
        globals = listOf(constant, left, if (shared) left else cell()),
        functions = listOf(HostImport(type) { arguments ->
            if (park) awaitCancellation()
            listOf(Value.I32((arguments.single() as Value.I32).v + 1))
        }),
    )
}

private suspend fun captureTransfer(source: Instance): ByteArray = coroutineScope {
    val invocation = async { source.invoke("run") }
    try {
        source.store.awaitSnapshotCapturable()
        assertEquals(StoreStatus.InHostImport, source.store.status.value)
        assertEquals(1, source.store.codeCacheStats().registerPrograms)
        val reference = KwasmSnapshot.capture(source)
        val output = ByteArray(reference.size)
        assertEquals(reference.size, KwasmSnapshot.captureInto(source, output))
        assertContentEquals(reference, output)
        output
    } finally {
        invocation.cancelAndJoin()
    }
}

internal suspend fun verifyPortableSnapshot(incoming: ByteArray?) = withTimeout(30_000L) {
    val module = Module.decode(WatComposer.compose(portableModule))
    val baselineStore = storeForTransfer()
    val sourceStore = storeForTransfer()
    val target = storeForTransfer()
    try {
        val baseline = Instance(baselineStore, module, transferImports())
        baselineStore.addFuel(200)
        val expected = baseline.invoke("run")
        assertEquals(listOf(Value.I32(46)), expected)

        val source = Instance(sourceStore, module, transferImports(park = true))
        sourceStore.addFuel(200)
        val encoded = captureTransfer(source)
        val snapshot = incoming ?: encoded

        // Refuse an incompatible host, then retry in the same store with the exact heap budget.
        for (incompatible in listOf(transferImports(bias = 6), transferImports(shared = false))) {
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(snapshot, module, target, incompatible)
            }
            assertEquals(Value.I32(0), incompatible.globals[1].value)
            assertEquals(0L, target.gcHeapStats().liveBytes)
        }
        val imports = transferImports()
        val restored = KwasmSnapshot.restore(snapshot, module, target, imports)
        assertEquals(0, target.codeCacheStats().registerPrograms)
        assertEquals(0, target.pendingImport?.functionIndex)
        assertEquals(46L, target.gcHeapStats().liveBytes)
        assertEquals(Value.I32(9), imports.globals[2].value)
        assertContentEquals(snapshot, KwasmSnapshot.capture(restored))
        assertEquals(expected, restored.resume())
        assertEquals(Value.I32(15), imports.globals[1].value)
        assertEquals(baselineStore.fuel, target.fuel)
        assertEquals(StoreStatus.Idle, target.status.value)
        assertContentEquals(encoded, snapshot)
        if (incoming != null) println("kwasm portable snapshot: restored external bytes")
        println("kwasm portable snapshot hex: ${encoded.toHexString()}")
    } finally {
        baselineStore.cancel()
        sourceStore.cancel()
        target.cancel()
    }
}

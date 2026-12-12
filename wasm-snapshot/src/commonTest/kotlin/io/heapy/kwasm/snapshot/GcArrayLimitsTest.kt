package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstantiationFailure
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class GcArrayLimitsTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (type (array (mut i8)))
          (type (array funcref))
          (import "host" "park" (func))
          (data "abcd")
          (elem func 0 0 0 0)
          (global (mut (ref null 0)) (ref.null 0))
          (func (export "new") (param i32) (result i32)
            (array.len (array.new 0 (i32.const 5) (local.get 0))))
          (func (export "default") (param i32) (result i32)
            (array.len (array.new_default 0 (local.get 0))))
          (func (export "fixed") (result i32)
            (array.len (array.new_fixed 0 4 (i32.const 1) (i32.const 2) (i32.const 3) (i32.const 4))))
          (func (export "data") (param i32) (result i32)
            (array.len (array.new_data 0 0 (i32.const 0) (local.get 0))))
          (func (export "elem") (param i32) (result i32)
            (array.len (array.new_elem 1 0 (i32.const 0) (local.get 0))))
          (func (export "save")
            (global.set 0 (array.new_default 0 (i32.const 4)))
            (call 0)))
    """.trimIndent()))

    private fun store(limit: Int) = Store(StoreConfig(
        canonicalizeNaNs = true,
        limits = ExecutionLimits(maxGcArrayElements = limit),
    ))

    private fun imports(park: Boolean = false) = ResolvedImports(
        functions = listOf(HostImport(module.functionType(0)) {
            if (park) awaitCancellation()
            emptyList()
        }),
    )

    @Test
    fun allAllocationFormsCheckTheElementLimitBeforeAllocating(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { ExecutionLimits(maxGcArrayElements = -1) }
        val bounded = Instance(store(3), module, imports())
        val empty = Instance(store(0), module, imports())
        for (export in listOf("new", "default")) {
            for (count in listOf(Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
                assertEquals(TrapKind.ARRAY_TOO_LARGE, assertFailsWith<WasmTrap> {
                    bounded.invoke(export, listOf(Value.I32(count)))
                }.kind)
            }
        }
        for (export in listOf("new", "default", "data", "elem", "fixed")) {
            if (export != "fixed") {
                assertEquals(listOf(Value.I32(0)), empty.invoke(export, listOf(Value.I32(0))))
                assertEquals(listOf(Value.I32(3)), bounded.invoke(export, listOf(Value.I32(3))))
            }
            val args = if (export == "fixed") emptyList() else listOf(Value.I32(4))
            assertEquals(TrapKind.ARRAY_TOO_LARGE, assertFailsWith<WasmTrap> { bounded.invoke(export, args) }.kind)
            assertEquals(listOf(Value.I32(4)), Instance(store(4), module, imports()).invoke(export, args))
        }
    }

    @Test
    fun sourceRangesAreCheckedBeforeAllocationLimits(): Unit = runBlocking {
        val bounded = Instance(store(3), module, imports())
        for ((export, kind) in listOf(
            "data" to TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS,
            "elem" to TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS,
        )) {
            for (count in listOf(5, -1)) {
                assertEquals(kind, assertFailsWith<WasmTrap> { bounded.invoke(export, listOf(Value.I32(count))) }.kind)
            }
        }
    }

    @Test
    fun constantExpressionsObserveTheSamePerStoreLimit() {
        for (constructor in listOf(
            "array.new 0 (i32.const 5) (i32.const 2)",
            "array.new_default 0 (i32.const 2)",
            "array.new_fixed 0 2 (i32.const 1) (i32.const 2)",
        )) {
            val module = Module.decode(WatComposer.compose("""
                (module (type (array i32)) (global (ref 0) ($constructor)))
            """.trimIndent()))
            Instance(store(2), module, ResolvedImports())
            val failure = assertFailsWith<InstantiationFailure> { Instance(store(1), module, ResolvedImports()) }
            assertEquals(TrapKind.ARRAY_TOO_LARGE, (failure.cause as WasmTrap).kind)
        }
    }

    @Test
    fun restoreChecksTheTargetLimitBeforeInstallingAnyGraph(): Unit = runBlocking {
        val source = Instance(store(4), module, imports(park = true))
        val bytes = withTimeout(30_000L) {
            val invocation = async { source.invoke("save") }
            try {
                source.store.awaitSnapshotCapturable()
                KwasmSnapshot.capture(source)
            } finally {
                invocation.cancelAndJoin()
            }
        }
        val target = Instance(store(3), module, imports())
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
        assertEquals(Value.NULL_GC, target.globals[0].value)
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, module, store(3), imports()) }
        // Even a target with more room must use the recorded execution policy.
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, module, store(5), imports()) }
        assertEquals(emptyList(), KwasmSnapshot.restore(bytes, module, store(4), imports()).resume())

        // An array descriptor must respect the configuration stated in the snapshot itself.
        val encodedLimit = sectionPayloadOffset(bytes, 1) + 8
        assertEquals(4, bytes[encodedLimit].toInt())
        val invalid = bytes.copyOf().apply { this[encodedLimit] = 3 }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(invalid, target) }
        assertEquals(Value.NULL_GC, target.globals[0].value)
    }
}

package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ArrayObject
import io.heapy.kwasm.GcArrayElements
import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.GuestException
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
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
import kotlin.test.assertSame
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class FunctionReferenceSnapshotTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (type ${'$'}t (func (result i32)))
          (type ${'$'}box (struct (field (ref ${'$'}t))))
          (type ${'$'}arr (array (ref ${'$'}t)))
          (import "host" "park" (func ${'$'}park (param funcref)))
          (table 1 funcref)
          (table 1 (ref null ${'$'}t))
          (global ${'$'}g (mut (ref null ${'$'}t)) (ref.null ${'$'}t))
          (global ${'$'}boxRoot (mut (ref null ${'$'}box)) (ref.null ${'$'}box))
          (global (mut exnref) (ref.null exn))
          (global (mut (ref null ${'$'}arr)) (ref.null ${'$'}arr))
          (tag (param (ref ${'$'}t)))
          (elem declare func ${'$'}f)
          (func ${'$'}f (type ${'$'}t) i32.const 77)
          (func (export "park")
            (call ${'$'}park (ref.func ${'$'}f)))
          (func (export "stack") (result funcref)
            ref.func ${'$'}f
            (call ${'$'}park (ref.func ${'$'}f)))
          (func (export "roots") (result i32)
            (local ${'$'}l (ref null ${'$'}t))
            (local.set ${'$'}l (ref.func ${'$'}f))
            (table.set 1 (i32.const 0) (ref.func ${'$'}f))
            (global.set ${'$'}g (ref.func ${'$'}f))
            (global.set ${'$'}boxRoot (struct.new ${'$'}box (ref.func ${'$'}f)))
            (call ${'$'}park (ref.func ${'$'}f))
            (i32.add
              (i32.add (call_ref ${'$'}t (local.get ${'$'}l)) (call_ref ${'$'}t (global.get ${'$'}g)))
              (i32.add (call_ref ${'$'}t (table.get 1 (i32.const 0)))
                (call_ref ${'$'}t (struct.get ${'$'}box 0 (global.get ${'$'}boxRoot)))))))
    """.trimIndent()))

    private fun store() = Store(StoreConfig(canonicalizeNaNs = true))

    private fun imports(observe: ((Value.Ref.Func) -> Unit)? = null) = ResolvedImports(
        functions = listOf(HostImport(module.functionType(0)) { args ->
            if (observe == null) awaitCancellation()
            observe(args.single() as Value.Ref.Func)
            emptyList()
        }),
    )

    private suspend fun capture(source: Instance, action: String): ByteArray = withTimeout(30_000L) {
        coroutineScope {
            val invocation = async { source.invoke(action) }
            try {
                source.store.awaitSnapshotCapturable()
                KwasmSnapshot.capture(source)
            } finally {
                invocation.cancelAndJoin()
            }
        }
    }

    @Test
    fun indexedReferencesInGlobalsLocalsTablesAndStructsRoundTrip(): Unit = runBlocking {
        val bytes = capture(Instance(store(), module, imports()), "roots")
        val restored = KwasmSnapshot.restore(bytes, module, store(), imports { })
        assertContentEquals(bytes, KwasmSnapshot.capture(restored))
        assertSame(restored, (restored.tables[1].get(0) as Value.Ref.Func).owner)
        assertSame(restored, (restored.globals[0].value as Value.Ref.Func).owner)
        assertEquals(listOf(Value.I32(308)), restored.resume())
    }

    @Test
    fun abstractStackAndPendingHostReferencesAcquireTheTargetOwner(): Unit = runBlocking {
        val bytes = capture(Instance(store(), module, imports()), "stack")
        var observed: Value.Ref.Func? = null
        val target = Instance(store(), module, imports { observed = it })
        KwasmSnapshot.restore(bytes, target)
        val result = target.resume().single() as Value.Ref.Func
        assertSame(target, result.owner)
        assertSame(target, observed?.owner)
        assertEquals(1, result.index)
    }

    @Test
    fun referencesInExceptionAndArrayPayloadsUseTheRestoredInstance(): Unit = runBlocking {
        val source = Instance(store(), module, imports())
        val reference = Value.Ref.Func(1, source)
        source.globals[2].set(Value.Ref.Exn(GuestException(source.tags[0], listOf(reference), tagIndex = 0)))
        val elements = GcArrayElements((module.types[2] as ArrayType).field.storage, 1)
        elements[0] = reference
        source.globals[3].set(Value.Ref.Gc(ArrayObject(source, 2, elements)))
        val bytes = capture(source, "park")
        val restored = KwasmSnapshot.restore(bytes, module, store(), imports { })
        val exception = checkNotNull((restored.globals[2].value as Value.Ref.Exn).value)
        val array = (restored.globals[3].value as Value.Ref.Gc).value as ArrayObject
        assertSame(restored, (exception.arguments.single() as Value.Ref.Func).owner)
        assertSame(restored, (array.elements.single() as Value.Ref.Func).owner)
        assertSame(source, reference.owner)
        assertContentEquals(bytes, KwasmSnapshot.capture(restored))
        assertEquals(emptyList(), restored.resume())
    }

    @Test
    fun validIndicesWithTheWrongSignatureAreRejectedBeforeMutation(): Unit = runBlocking {
        val bytes = capture(Instance(store(), module, imports()), "roots")
        val target = Instance(store(), module, imports { })
        val table = sectionPayloadOffset(bytes, 3)
        val typedEntry = table + 4 + 4 + 5 + 4
        assertEquals(5, bytes[typedEntry].toInt()) // funcref
        assertEquals(1, bytes[typedEntry + 1].toInt())
        bytes[typedEntry + 1] = 0 // park takes funcref and returns no values
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
        assertEquals(Value.NULL_FUNC, target.tables[1].get(0))
        assertEquals(Value.NULL_FUNC, target.globals[0].value)
    }

    @Test
    fun referencesToAnotherInstanceCannotSilentlyChangeMeaning(): Unit = runBlocking {
        val store = store()
        val source = Instance(store, module, imports())
        val other = Instance(store, module, imports())
        source.tables[0].set(0, Value.Ref.Func(1, other))
        assertFailsWith<SnapshotStateException> { capture(source, "park") }
    }
}

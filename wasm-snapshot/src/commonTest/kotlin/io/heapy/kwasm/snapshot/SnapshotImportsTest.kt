package io.heapy.kwasm.snapshot

import io.heapy.kwasm.GlobalInstance
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SnapshotImportsTest {
    private fun store() = Store(StoreConfig(canonicalizeNaNs = true))

    private fun module(imports: String, run: String = "") = Module.decode(WatComposer.compose("""
        (module
            (import "host" "pause" (func))
            $imports
            (func (export "run") $run))
    """.trimIndent()))

    private fun pause(module: Module, park: Boolean) = HostImport(module.functionType(0)) {
        if (park) awaitCancellation()
        emptyList()
    }

    private fun constant(type: ValType, value: Value) =
        GlobalInstance(GlobalType(type, Mutability.CONST)).apply { init(value) }

    private fun globals(module: Module, vararg values: GlobalInstance, park: Boolean = false) =
        ResolvedImports(functions = listOf(pause(module, park)), globals = values.toList())

    private suspend fun capture(source: Instance, hooks: SnapshotHooks? = null): ByteArray = withTimeout(15_000L) {
        val invocation = async { source.invoke("run") }
        try {
            source.store.awaitSnapshotCapturable()
            KwasmSnapshot.capture(source, hooks)
        } finally {
            invocation.cancelAndJoin()
            source.store.cancel()
        }
    }

    @Test
    fun bothRestorePathsLeaveAnotherInstancesConstantAlone(): Unit = runBlocking {
        val module = module("""(import "h" "version" (global i32))""", "(result i32) call 0 global.get 0")
        fun version(v: Int) = constant(ValType.I32, Value.I32(v))
        val bytes = capture(Instance(store(), module, globals(module, version(1), park = true)))
        val store = store()
        val binding = version(2)
        val imports = globals(module, binding)
        val sibling = Instance(store, module, imports)
        try {
            val existing = Instance(store, module, imports)
            assertContains(assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(bytes, existing)
            }.message.orEmpty(), "immutable imported global 0")
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, module, store, imports) }
            assertEquals(listOf(Value.I32(2)), sibling.invoke("run"))
            val compatible = KwasmSnapshot.restore(bytes, module, store, globals(module, version(1)))
            assertEquals(listOf(Value.I32(1)), compatible.resume())
        } finally {
            store.cancel()
        }
    }

    @Test
    fun constantFloatsCompareCanonicalBitsWithoutChangingHostValues(): Unit = runBlocking {
        val module = module("""
            (import "h" "nan" (global f32))
            (import "h" "zero" (global f64))
        """, "call 0")
        fun values(nan: Int, zero: Double, park: Boolean = false) = globals(
            module,
            constant(ValType.F32, Value.F32(Float.fromBits(nan))),
            constant(ValType.F64, Value.F64(zero)),
            park = park,
        )
        val bytes = capture(Instance(store(), module, values(0x7fc00042, -0.0, park = true)))
        val store = store()
        try {
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(bytes, module, store, values(0x7f800000, -0.0))
            }
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(bytes, module, store, values(0x7fc00042, 0.0))
            }
            val compatible = values(0x7fc00001, -0.0)
            KwasmSnapshot.restore(bytes, module, store, compatible).resume()
            assertEquals(0x7fc00001, (compatible.globals.first().value as Value.F32).v.toRawBits())
        } finally {
            store.cancel()
        }
    }

    @Test
    fun constantHostReferencesRequireRehydratedIdentity(): Unit = runBlocking {
        data class Token(val id: Int)
        val module = module("""(import "h" "token" (global externref))""", "call 0")
        fun token(value: Token) = constant(ValType.Ref.ExternRef, Value.Ref.Host(value))
        val target = Token(1)
        val hooks = object : SnapshotHooks {
            override fun externalizeExternRef(handle: Int): ByteArray? = null
            override fun rehydrateExternRef(key: ByteArray): Int? = null
            override fun externalizeHostExternRef(value: Any) = byteArrayOf(1)
            override fun rehydrateHostExternRef(key: ByteArray): Any = target
        }
        val bytes = capture(Instance(store(), module, globals(module, token(Token(1)), park = true)), hooks)
        val store = store()
        try {
            val equal = Token(1)
            val host = token(equal)
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(bytes, module, store, globals(module, host), hooks)
            }
            assertSame(equal, (host.value as Value.Ref.Host).value)
            KwasmSnapshot.restore(bytes, module, store, globals(module, token(target)), hooks).resume()
        } finally {
            store.cancel()
        }
    }
}

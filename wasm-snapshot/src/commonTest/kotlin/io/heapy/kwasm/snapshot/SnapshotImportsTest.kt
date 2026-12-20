package io.heapy.kwasm.snapshot

import io.heapy.kwasm.GlobalInstance
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.HostRestoreTarget
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstanceScopedHostSnapshotParticipant
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TableInstance
import io.heapy.kwasm.TagInstance
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ExternRefType
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.TableType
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

    private suspend fun capture(
        source: Instance,
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): ByteArray = withTimeout(15_000L) {
        val invocation = async { source.invoke("run") }
        try {
            source.store.awaitSnapshotCapturable()
            KwasmSnapshot.capture(source, hooks, limits)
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
    fun constantFloatsRequireTheSamePayloadAndSignWithoutChangingHostValues(): Unit = runBlocking {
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
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(bytes, module, store, values(0x7fc00001, -0.0))
            }
            val compatible = values(0x7fc00042, -0.0)
            KwasmSnapshot.restore(bytes, module, store, compatible).resume()
            assertEquals(0x7fc00042, (compatible.globals.first().value as Value.F32).v.toRawBits())
        } finally {
            store.cancel()
        }
    }

    @Test
    fun constantHostReferencesRequireRehydratedIdentity(): Unit = runBlocking {
        data class Token(val id: Int)
        val module = module("""(import "h" "token" (global externref))""", "call 0")
        fun token(value: Token) = constant(ExternRefType, Value.Ref.Host(value))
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

    @Test
    fun globalAliasesAreCheckedBeforeMutationAndRehydration(): Unit = runBlocking {
        val module = module("""
            (import "h" "a" (global (mut i32)))
            (import "h" "b" (global (mut i32)))
            (import "h" "c" (global (mut i32)))
            (import "h" "object" (global (mut externref)))
            (global i32 (i32.const 77))
        """, "(result i32) call 0 global.get 4 global.set 0 global.get 1")
        var rehydrations = 0
        val hooks = object : SnapshotHooks {
            override fun externalizeExternRef(handle: Int) = byteArrayOf(42)
            override fun rehydrateExternRef(key: ByteArray): Int = 42.also { rehydrations++ }
        }
        fun variable(v: Int) = GlobalInstance(GlobalType(ValType.I32, Mutability.VAR)).apply { set(Value.I32(v)) }
        fun bindings(a: GlobalInstance, b: GlobalInstance, c: GlobalInstance, park: Boolean = false): ResolvedImports {
            val obj = GlobalInstance(GlobalType(ExternRefType, Mutability.VAR))
            obj.set(Value.Ref.Extern(42))
            return globals(module, a, b, c, obj, park = park)
        }
        val shared = variable(5)
        val snapshot = capture(Instance(store(), module, bindings(shared, shared, variable(5), true)), hooks)
        val separate = capture(Instance(store(), module, bindings(variable(10), variable(3), variable(2), true)), hooks)
        val target = store()
        val a = variable(99)
        val b = variable(23)
        try {
            // Different groups with the same number of aliases must also fail.
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(snapshot, module, target, bindings(a, b, a), hooks)
            }
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(snapshot, module, target, bindings(a, b, variable(9)), hooks)
            }
            val existing = Instance(target, module, bindings(a, a, b))
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(separate, existing, hooks) }
            assertEquals(0, rehydrations)
            assertEquals(Value.I32(99), a.value)
            assertEquals(Value.I32(23), b.value)
            assertEquals(listOf(Value.I32(77)), KwasmSnapshot.restore(snapshot, existing, hooks).resume())
            assertEquals(1, rehydrations)
            assertEquals(Value.I32(77), a.value)
            assertEquals(Value.I32(5), b.value)
        } finally {
            target.cancel()
        }
    }

    @Test
    fun participantsValidatePendingCallsAndProjectedMemorySizesBeforeCommit(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "host" "pause" (func (param i32)))
              (import "host" "a" (memory 1 4))
              (import "host" "b" (memory 1 4))
              (memory 1 4)
              (func (export "run") i32.const 77 call 0))
        """.trimIndent()))
        var committed = false
        lateinit var installed: HostRestoreTarget
        var reject = true
        fun instance(park: Boolean): Instance {
            val memory = MemoryInstance(MemoryType(Limits(1u, 4u)))
            val guest = Instance(store(), module, ResolvedImports(
                functions = listOf(pause(module, park)),
                memories = listOf(memory, memory),
            ))
            guest.store.registerHostSnapshotParticipant(guest, object : InstanceScopedHostSnapshotParticipant {
                override val id = "test.projected-memory"
                override fun capture(instance: Instance, hooks: HostSnapshotHooks?) = byteArrayOf()
                override fun prepareRestore(
                    payload: ByteArray,
                    target: HostRestoreTarget,
                    hooks: HostSnapshotHooks?,
                ): HostSnapshotRestore {
                    assertSame(guest, target.instance)
                    assertEquals(0, target.pendingImport?.functionIndex)
                    assertEquals(listOf(Value.I32(77)), target.pendingImport?.arguments)
                    assertEquals(listOf(2L, 2L, 3L), (0..2).map { target.memoryByteSize(it) / 65_536 })
                    assertEquals(listOf(1uL, 1uL, 1uL), guest.memories.map { it.sizeInPages })
                    if (reject) throw SnapshotStateException("host validation rejected the call")
                    assertEquals(false, target.isImportPending)
                    return HostSnapshotRestore {
                        installed = target
                        committed = true
                    }
                }
            })
            return guest
        }
        val source = instance(park = true)
        source.memories[0].grow(1)
        source.memories[2].grow(2)
        val bytes = capture(source)
        val target = instance(park = false)
        try {
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
            assertEquals(false, committed)
            reject = false
            KwasmSnapshot.restore(bytes, target)
            assertEquals(true, committed)
            assertEquals(true, installed.isImportPending)
            assertEquals(listOf(2uL, 2uL, 3uL), target.memories.map { it.sizeInPages })
            assertEquals(emptyList(), target.resume())
            assertEquals(false, installed.isImportPending)
        } finally {
            target.store.cancel()
        }
    }

    @Test
    fun importedStorageIsChargedAndCopiedOnce(): Unit = runBlocking {
        val module = module("""
            (import "h" "a" (memory 1 4))
            (import "h" "b" (memory 1 4))
            (import "h" "x" (table 1 4 funcref))
            (import "h" "y" (table 1 4 funcref))
        """, """
            (result i32 i32) call 0
            i32.const 1 memory.grow 0 drop memory.size 1
            ref.null func i32.const 1 table.grow 0 drop table.size 1
        """)
        fun memory() = MemoryInstance(MemoryType(Limits(1u, 4u)))
        fun table() = TableInstance(TableType(FuncRefType, Limits(1u, 4u)))
        fun instance(store: Store, park: Boolean = false, splitMemory: Boolean = false, splitTable: Boolean = false): Instance {
            val memory = memory()
            val table = table()
            return Instance(store, module, ResolvedImports(
                functions = listOf(pause(module, park)),
                memories = listOf(memory, if (splitMemory) memory() else memory),
                tables = listOf(table, if (splitTable) table() else table),
            ))
        }
        val limits = SnapshotLimits(maxTotalMemoryBytes = 65_536, maxTableElements = 1)
        val source = instance(store(), park = true)
        source.memories[0].borrowBytes()[7] = 9
        val bytes = capture(source, limits = limits)
        val store = store()
        try {
            for (bad in listOf(instance(store, splitMemory = true), instance(store, splitTable = true))) {
                assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, bad) }
                assertEquals(0, bad.memories[0].loadByte(7))
            }
            val result = KwasmSnapshot.restore(bytes, instance(store), limits = limits)
            assertEquals(9, result.memories[1].loadByte(7))
            assertEquals(listOf(Value.I32(2), Value.I32(2)), result.resume())
        } finally {
            store.cancel()
        }
    }

    @Test
    fun throwingThroughTheSecondTagAliasSurvivesCaptureAndRethrow(): Unit = runBlocking {
        val module = module("""
            (import "h" "a" (tag (param i32)))
            (import "h" "b" (tag (param i32)))
            (global (mut exnref) (ref.null exn))
        """, """
            (result i32)
            (global.set 0 (block (result exnref)
              (try_table (catch_all_ref 0) (throw 1 (i32.const 77)))
              unreachable))
            (call 0)
            (block (result i32)
              (try_table (catch 0 0) (throw_ref (global.get 0)))
              unreachable)
        """)
        fun tag() = TagInstance(FuncType(listOf(ValType.I32), emptyList()))
        fun bindings(first: TagInstance, second: TagInstance = first, park: Boolean = false) =
            ResolvedImports(functions = listOf(pause(module, park)), tags = listOf(first, second))
        val bytes = capture(Instance(store(), module, bindings(tag(), park = true)))
        val store = store()
        try {
            assertFailsWith<SnapshotStateException> {
                KwasmSnapshot.restore(bytes, module, store, bindings(tag(), tag()))
            }
            val hostTag = tag()
            val restored = KwasmSnapshot.restore(bytes, module, store, bindings(hostTag))
            assertSame(hostTag, (restored.globals.single().value as Value.Ref.Exn).value?.tag)
            assertEquals(listOf(Value.I32(77)), restored.resume())
        } finally {
            store.cancel()
        }
    }
}

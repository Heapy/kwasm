package io.heapy.kwasm.snapshot

import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeControlSnapshot
import io.heapy.kwasm.RuntimeFrameSnapshot
import io.heapy.kwasm.RuntimePendingImportSnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SnapshotContinuationTest {
    @Test
    fun anUnpaidCallResolvesTheTableOnlyAfterResumption() {
        val module = Module.decode(WatComposer.compose("""
            (module
              (type (func (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) func 0)
              (func (type 0) i32.const 1)
              (func (type 0) i32.const 42)
              (func (export "run") (type 0) i32.const 0 call_indirect (type 0)))
        """.trimIndent()))
        checkDeferredRead(module, initialFuel = 1) { guest ->
            guest.tables.single().set(0, Value.Ref.Func(1, guest))
        }
    }

    @Test
    fun aGetterCanParkAfterTheCastAndReadTheFieldAfterRestore() {
        val module = Module.decode(WatComposer.compose("""
            (module
              (type (struct (field (mut i32))))
              (global (ref 0) (struct.new 0 (i32.const 1)))
              (func (param anyref) (result i32) (local (ref null 0))
                local.get 0 ref.cast (ref null 0) local.tee 1 struct.get 0 0 return)
              (func (export "run") (result i32) global.get 0 call 0))
        """.trimIndent()))
        checkDeferredRead(module, initialFuel = 5) { guest ->
            val receiver = guest.globals.single().value as Value.Ref.Gc
            receiver.value!![0] = Value.I32(42)
        }
    }

    private fun checkDeferredRead(module: Module, initialFuel: Long, mutate: (Instance) -> Unit): Unit = runBlocking {
        val config = StoreConfig(
            canonicalizeNaNs = true,
            fuelEnabled = true,
            initialFuel = initialFuel,
            fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
        )
        val source = Instance(Store(config), module, ResolvedImports())
        val restored = Instance(Store(config), module, ResolvedImports())
        val invocation = async { source.invoke("run") }
        try {
            withTimeout(30_000) {
                source.store.awaitSnapshotCapturable()
                assertEquals(StoreStatus.WaitingForFuel, source.store.status.value)
                KwasmSnapshot.restore(KwasmSnapshot.capture(source), restored)
                for (guest in listOf(source, restored)) {
                    assertEquals(0L, guest.store.fuel)
                    mutate(guest)
                    guest.store.addFuel(2)
                }
                assertEquals(listOf(Value.I32(42)), invocation.await())
                assertEquals(listOf(Value.I32(42)), restored.resume())
                assertEquals(0L, source.store.fuel)
                assertEquals(0L, restored.store.fuel)
            }
        } finally {
            invocation.cancelAndJoin()
            source.store.cancel()
            restored.store.cancel()
        }
    }

    @Test
    fun liveFloatPayloadsSurviveAHostCallAndResumeBeforeReinterpretation(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (param f32 f64) (result i32 i64)
              local.get 0
              call 0 drop
              i32.reinterpret_f32
              local.get 1 f64.neg i64.reinterpret_f64)
        """)
        val low = 0xff81_2345u.toInt()
        val high = 0x7ff8_0123_4567_89abL
        val args = listOf(Value.F32(Float.fromBits(low)), Value.F64(Double.fromBits(high)))
        val expected = listOf(Value.I32(low), Value.I64(high xor Long.MIN_VALUE))
        val bytes = capture(module, args)
        val restored = instance(module)
        KwasmSnapshot.restore(bytes, restored)
        assertContentEquals(bytes, KwasmSnapshot.capture(restored))
        assertEquals(expected, restored.resume())
        assertEquals(expected, instance(module).invoke("run", args))
    }

    @Test
    fun aLocalAwaitingItsFirstAssignmentCanBeRestored(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32) (local (ref func))
              call 0 drop
              ref.func 2 local.set 0
              local.get 0 ref.is_null)
        """)
        val bytes = capture(module)
        val restored = instance(module)
        KwasmSnapshot.restore(bytes, restored)
        assertContentEquals(bytes, KwasmSnapshot.capture(restored))
        assertEquals(listOf(Value.I32(0)), restored.resume())
    }

    @Test
    fun anInitializedNonNullLocalCannotBeCleared(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32) (local (ref func))
              ref.func 2 local.set 0
              call 0 drop
              local.get 0 ref.is_null)
        """)
        checkRejected(module) { state ->
            val frame = state.frames.single()
            state.changed(frames = listOf(frame.changed(locals = listOf(Value.NULL_FUNC))))
        }
    }

    @Test
    fun parkedCallerOperandsNeedTheExactHeightAndTypes(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32)
              i32.const 5
              block (result i32)
                call 0
              end
              i32.add)
        """)
        for (stack in listOf(emptyList(), listOf(Value.I64(5)), listOf(Value.I32(5), Value.I32(1)))) {
            checkRejected(module) { it.changed(values = stack) }
        }
        checkRejected(module) { state ->
            val frame = state.frames.single()
            val controls = frame.controls
            state.changed(frames = listOf(frame.changed(
                controls = listOf(controls.first(), controls.last().changed(base = 0)),
            )))
        }
    }

    @Test
    fun aPendingImportMustFollowAnActualCallWithTheRightResults(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32)
              nop call 0)
        """)
        checkRejected(module) { state ->
            val frame = state.frames.single()
            val control = frame.controls.single().changed(pc = 1)
            state.changed(frames = listOf(frame.changed(controls = listOf(control))))
        }
        checkRejected(module) { it.changed(pending = RuntimePendingImportSnapshot(1, emptyList())) }
    }

    @Test
    fun theCalleeStartsAfterAllLiveCallerOperands(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32) i32.const 5 call 3 i32.add)
            (func (result i32) call 0)
        """)
        checkRejected(module) { state ->
            val callee = state.frames.last()
            state.changed(frames = listOf(
                state.frames.first(),
                callee.changed(base = 0, controls = listOf(callee.controls.single().changed(base = 0))),
            ))
        }
        val restored = instance(module)
        KwasmSnapshot.restore(capture(module), restored)
        assertEquals(listOf(Value.I32(42)), restored.resume())
    }

    @Test
    fun aTailCallCanReplaceAFunctionWhileItsCallerWaits(): Unit = runBlocking {
        for (call in listOf(
            "return_call 0",
            "i32.const 0 return_call_indirect (type 0)",
            "ref.func 0 return_call_ref 0",
        )) {
            val module = module("""
                (table 1 funcref)
                (elem (i32.const 0) func 0)
                (func (export "run") (result i32) i32.const 5 call 3 i32.add)
                (func (result i32) i64.const -1 $call)
            """)
            val bytes = capture(module)
            val restored = instance(module)
            KwasmSnapshot.restore(bytes, restored)
            assertContentEquals(bytes, KwasmSnapshot.capture(restored))
            assertEquals(listOf(Value.I32(42)), restored.resume())
        }
    }

    @Test
    fun indirectAndTypedHostCallsRestoreTheirResultSlots(): Unit = runBlocking {
        for (call in listOf(
            "i32.const 0 call_indirect (type 0)",
            "ref.func 0 call_ref 0",
        )) {
            val module = module("""
                (table 1 funcref)
                (elem (i32.const 0) func 0)
                (func (export "run") (result i32) i32.const 5 $call i32.add)
            """)
            val restored = instance(module)
            KwasmSnapshot.restore(capture(module), restored)
            assertEquals(listOf(Value.I32(42)), restored.resume())
            checkRejected(module) { it.changed(pending = RuntimePendingImportSnapshot(1, emptyList())) }
        }
    }

    @Test
    fun aCatchCanReachTheInstructionAfterANonReturningBlock(): Unit = runBlocking {
        val module = module("""
            (tag)
            (func (export "run") (result i32)
              block
                try_table (catch_all 0) throw 0 end
              end
              call 0)
        """)
        val restored = instance(module)
        KwasmSnapshot.restore(capture(module), restored)
        assertEquals(listOf(Value.I32(37)), restored.resume())
    }

    @Test
    fun executionCannotResumeInDeadCodeOrWithoutAnOwningFrame(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32)
              call 0 return call 0)
        """)
        checkRejected(module) { state ->
            val frame = state.frames.single()
            val dead = frame.controls.single().changed(pc = 3)
            state.changed(frames = listOf(frame.changed(controls = listOf(dead))))
        }
        checkRejected(module) { it.changed(values = listOf(Value.I32(1)), frames = emptyList()) }
    }

    @Test
    fun recursiveActivationsAtDifferentCallSitesShareAValidationPass(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32) i32.const 128 call 3)
            (func (param i32) (result i32)
              local.get 0 if
                local.get 0 i32.const 1 i32.and if
                  i32.const 1 local.get 0 i32.const 1 i32.sub call 3 i32.add return
                end
                i32.const 2 local.get 0 i32.const 1 i32.sub call 3 i32.add return
              end
              call 0)
        """)
        val restored = instance(module)
        val bytes = capture(module)
        KwasmSnapshot.restore(bytes, restored)
        assertContentEquals(bytes, KwasmSnapshot.capture(restored))
        assertEquals(listOf(Value.I32(37 + 64 * 3)), restored.resume())
    }

    @Test
    fun concurrentRestoresKeepDifferentArmsAtTheSamePcSeparate(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (param i32) (result i32)
              local.get 0 if (result i32)
                i32.const 5 call 0 i32.add
              else
                i64.const 7 call 0 drop i32.wrap_i64
              end)
        """)
        val branches = listOf(
            capture(module, listOf(Value.I32(0))) to 7,
            capture(module, listOf(Value.I32(1))) to 42,
        )
        List(4) { worker ->
            async(Dispatchers.Default) {
                repeat(16) { iteration ->
                    val (bytes, result) = branches[(worker + iteration) % branches.size]
                    val restored = instance(module)
                    KwasmSnapshot.restore(bytes, restored)
                    assertEquals(listOf(Value.I32(result)), restored.resume())
                }
            }
        }.forEach { it.await() }
    }

    @Test
    fun repeatedRestoresStillCheckTheValuesAtTheCachedSite(): Unit = runBlocking {
        val module = module("""
            (func (export "run") (result i32) i32.const 5 call 0 i32.add)
        """)
        val restored = instance(module)
        KwasmSnapshot.restore(capture(module), restored)
        assertEquals(listOf(Value.I32(42)), restored.resume())
        checkRejected(module) { it.changed(values = listOf(Value.I64(5))) }
    }

    private fun module(functions: String): Module = Module.decode(WatComposer.compose("""
        (module
          (import "host" "one" (func (result i32)))
          (import "host" "two" (func (result i64)))
          (memory 1)
          $functions)
    """.trimIndent()))

    private fun instance(module: Module, pause: Boolean = false): Instance = Instance(
        Store(StoreConfig(canonicalizeNaNs = true)),
        module,
        ResolvedImports(functions = listOf(
            HostImport(module.functionType(0)) {
                if (pause) awaitCancellation()
                listOf(Value.I32(37))
            },
            HostImport(module.functionType(1)) { listOf(Value.I64(99)) },
        )),
    )

    private suspend fun capture(module: Module, args: List<Value> = emptyList()): ByteArray = withTimeout(30_000L) {
        val source = instance(module, pause = true)
        val invocation = async { source.invoke("run", args) }
        try {
            source.store.awaitSnapshotCapturable()
            KwasmSnapshot.capture(source)
        } finally {
            invocation.cancelAndJoin()
        }
    }

    private suspend fun checkRejected(module: Module, change: (RuntimeStoreSnapshot) -> RuntimeStoreSnapshot) {
        val original = capture(module)
        val target = instance(module)
        val state = SnapshotBinary.decode(original, null, SnapshotLimits()).state
        val changed = SnapshotBinary.encode(target, target.store, change(state), null, SnapshotLimits(), emptyList())
        val memory = target.memories.single()
        memory.borrowBytes()[0] = 77
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(changed, target) }
        assertEquals(StoreStatus.Idle, target.store.status.value)
        assertEquals(77, memory.loadByte(0))
        KwasmSnapshot.restore(original, target)
        assertEquals(0, memory.loadByte(0))
    }

    private fun RuntimeStoreSnapshot.changed(
        values: List<Value> = valueStack(),
        frames: List<RuntimeFrameSnapshot> = this.frames,
        pending: RuntimePendingImportSnapshot? = pendingImport,
    ) = RuntimeStoreSnapshot(instance, values, frames, pending, fuel, instructionsUntilCheckpoint)

    private fun RuntimeFrameSnapshot.changed(
        locals: List<Value> = locals(),
        base: Int = stackBase,
        controls: List<RuntimeControlSnapshot> = this.controls,
    ) = RuntimeFrameSnapshot(functionIndex, locals, base, controls)

    private fun RuntimeControlSnapshot.changed(pc: Int = this.pc, base: Int = stackBase) =
        RuntimeControlSnapshot(kind, bodyPath, pc, base, parameterCount, resultCount, labelArity, caughtException)
}

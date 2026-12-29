package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.AtomicOrder
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.binary.WasmDecodeException
import io.heapy.kwasm.wat.WatComposer
import io.heapy.kwasm.wat.WatException
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class AcquireReleaseTest {
    private val features = ModuleFeatures(threads = true, acquireReleaseAtomics = true)

    @Test
    fun orderingUsesOneByteBetweenTheMemoryIndexAndTheOffset() {
        // wasm-tools 1.264.0 accepts the ordering last. The draft spells it before offset.
        for ((op, hex) in listOf(
            "i32.atomic.load" to "fe100200", "i32.atomic.load seqcst" to "fe10120000",
            "i32.atomic.load acqrel" to "fe10120100", "i32.atomic.rmw.add acqrel" to "fe1e121100",
            "i64.atomic.rmw.xchg 1 acqrel offset=8 align=8" to "fe4253011108",
            "atomic.fence acqrel" to "fe0301", "atomic.fence seqcst" to "fe0300", "pause" to "fe04",
        )) {
            val text = "(module (memory 1) (memory 1) (func unreachable $op unreachable))"
            val bytes = WatComposer.compose(text)
            val suffix = (hex + "000b").hexToByteArray()
            assertContentEquals(suffix, bytes.copyOfRange(bytes.size - suffix.size, bytes.size), op)
            val module = Module.decode(bytes, features = features)
            if ("acqrel" in op || op == "pause" || op == "i32.atomic.load seqcst") {
                assertFailsWith<UnsupportedFeature>(op) {
                    ModuleValidator.validate(module, features = ModuleFeatures(threads = true))
                }
            }
        }
    }

    @Test
    fun mixedOrderingsAndOrdersOnWaitNotifyOrPlainMemoryAreMalformed() {
        fun binary(op: String) = WatComposer.compose("(module (memory 1) (func unreachable $op unreachable))")
        for (op in listOf("i32.atomic.rmw.add", "i64.atomic.rmw.cmpxchg", "i32.atomic.load", "i32.atomic.store")) {
            for (order in listOf(2, 0x10, 0x12, 0xff, if ("rmw" in op) 1 else 0x11)) {
                val bytes = binary("$op acqrel")
                bytes[bytes.lastIndex - 3] = order.toByte()
                assertFailsWith<WasmDecodeException>("$op $order") { Module.decode(bytes, features = features) }
            }
        }
        for (sub in 0..2) {
            val bytes = binary("i32.atomic.load acqrel")
            bytes[bytes.lastIndex - 5] = sub.toByte()
            assertFailsWith<WasmDecodeException> { Module.decode(bytes, features = features) }
        }
        val plain = binary("i32.load")
        plain[plain.lastIndex - 3] = 0x12
        assertFailsWith<WasmDecodeException> { Module.decode(plain, features = features) }
        for (op in listOf("i32.load", "memory.atomic.wait32", "memory.atomic.wait64", "memory.atomic.notify", "pause")) {
            assertFailsWith<WatException>(op) { binary("$op acqrel") }
        }
        val array = WatComposer.compose("""
            (module (type (array (mut i8))) (func unreachable i32.atomic.load (type 0) acqrel drop))
        """)
        assertFailsWith<InvalidModule> { Module.decode(array, features = features.copy(multibyteArrayAccess = true)) }
    }

    @Test
    fun anAcquiredFlagAlwaysPublishesThePayload(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module (memory 1 1 shared)
              (func (export "send")
                i32.const 4 i32.const 42 i32.store
                atomic.fence acqrel
                i32.const 0 i32.const 1 i32.atomic.store acqrel)
              (func (export "receive") (result i32 i32)
                loop
                  pause i32.const 0 i32.atomic.load acqrel i32.eqz br_if 0
                end
                i32.const 4 i32.load
                i32.const 0 i32.const 1 i32.const 2 i32.atomic.rmw.cmpxchg acqrel))
        """), features = features)
        suspend fun run(quantum: Int, senderFirst: Boolean, step: Boolean): Long {
            val observed = mutableSetOf<String>()
            val prices = InstructionCostTable { instruction ->
                if (instruction is Instr.Atomic) {
                    val op = instruction.operation
                    if (op.acceptsOrder) assertEquals(AtomicOrder.AcquireRelease, instruction.order)
                    observed.add(op.mnemonic)
                }
                1L
            }
            val group = GuestThreads(Store(StoreConfig(
                fuelEnabled = true, initialFuel = 5_000, instructionCosts = if (step) prices else null,
            )), quantum = quantum)
            try {
                val instance = Instance(group.store, module, ResolvedImports())
                if (senderFirst) group.start(instance, "send")
                val reader = group.start(instance, "receive")
                if (!senderFirst) group.start(instance, "send")
                assertEquals(ThreadProgress.Complete, group.run())
                assertEquals(listOf(Value.I32(42), Value.I32(1)), group.takeResult(reader))
                assertEquals(2, instance.memories.single().loadI32(0))
                if (step) assertEquals(
                    setOf("pause", "i32.atomic.load", "atomic.fence", "i32.atomic.store", "i32.atomic.rmw.cmpxchg"),
                    observed,
                )
                return group.store.fuel
            } finally {
                group.store.cancel()
            }
        }
        for (quantum in 1..16) for (senderFirst in listOf(false, true)) {
            assertEquals(run(quantum, senderFirst, true), run(quantum, senderFirst, false))
        }
    }
}

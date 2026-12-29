package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope

internal suspend fun verifyNumericTransfer(incoming: ByteArray?): ByteArray = coroutineScope {
    val features = ModuleFeatures(
        halfPrecision = true, roundingVariants = true, multibyteArrayAccess = true, relaxedDeadCodeValidation = true,
    )
    val program = WatComposer.compose("""
        (module
          (type (array (mut i16)))
          (func (export "run") (result v128 i64 i32) (local (ref 0))
            i32.const 14 array.new_default 0 local.set 0
            local.get 0 i32.const 3 f32.const 1.5 f16x8.splat v128.store (type 0) offset=2 align=1
            local.get 0 i32.const 5 v128.load (type 0) f16x8.neg
            f64.const 1 f64.const 0x1p-1074 f64.add_ceil
            i64.reinterpret_f64
            local.get 0 i32.const 4 i32.load (type 0) offset=1
            return f64.const 0))
    """)
    val module = Module.decode(program, features = features)
    val config = StoreConfig(
        canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 15,
        fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend,
    )
    val stepped = CorpusMode.Stepped.store()
    val source = Instance(Store(config), module, ResolvedImports())
    val target = Store(config)
    val running = async { source.invoke("run") }
    try {
        val expected = Instance(stepped, module, ResolvedImports()).invoke("run")
        assertEquals(listOf(
            Value.V128("00be".repeat(8).hexToByteArray()), Value.I64(1.0.toRawBits() + 1), Value.I32(0x3e003e00),
        ), expected)
        source.store.awaitSnapshotCapturable()
        assertEquals(StoreStatus.WaitingForFuel, source.store.status.value)
        val captured = KwasmSnapshot.capture(source)
        val bytes = incoming ?: captured
        assertContentEquals(captured, bytes)
        val restored = KwasmSnapshot.restore(bytes, Module.decode(program, features = features), target)
        assertContentEquals(bytes, KwasmSnapshot.capture(restored))
        target.addFuel(16)
        assertEquals(expected, restored.resume())
        assertEquals(Long.MAX_VALUE - stepped.fuel, 31L - target.fuel)
        if (incoming != null) println("kwasm numeric snapshot: restored external bytes")
        captured
    } finally {
        running.cancelAndJoin()
        source.store.cancel()
        target.cancel()
        stepped.cancel()
    }
}

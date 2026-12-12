package io.heapy.kwasm.tck

import io.heapy.kwasm.Linker
import io.heapy.kwasm.Store
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking

/** Exercise the test composer through the binary decoder, linker and runtime. */
class WatExecutionTest {
    private fun module(wat: String): Module = Module.decode(WatComposer.compose(wat))

    @Test
    fun mixedImportsAndForwardExportsKeepSeparateIndexSpaces(): Unit = runBlocking {
        val store = Store()
        val provider = Linker().instantiate(
            module(
                """
                (module
                  (global (export "base") i32 (i32.const 39))
                  (memory (export "mem") 1)
                  (table (export "tab") 1 funcref)
                  (func (export "inc") (param i32) (result i32) (i32.add (local.get 0) (i32.const 1))))
                """,
            ),
            store,
        )
        val consumer = Linker().defineInstance("env", provider).instantiate(
            module(
                $$"""
                (module
                  (import "env" "base" (global $base i32))
                  (memory $mem (export "alias") (import "env" "mem") 1)
                  (import "env" "tab" (table $tab 1 funcref))
                  (import "env" "inc" (func $inc (type $unary)))
                  (export "run" (func $run))
                  (start $init)
                  (global $state (export "state") (mut i32) (global.get $base))
                  (func $init (global.set $state (call $inc (global.get $state))))
                  (func $run (type $unary) (local $tmp i32)
                    (local.set $tmp (call $inc (global.get $state)))
                    (i32.add (local.get 0) (local.get $tmp)))
                  (type $unary (func (param i32) (result i32))))
                """,
            ),
            store,
        )
        consumer.runStart()
        assertSame(provider.exportedMemory("mem"), consumer.exportedMemory("alias"))
        assertEquals(listOf(Value.I32(42)), consumer.invoke("run", listOf(Value.I32(1))))
    }

    @Test
    fun activeAndPassiveDataSegmentsUseTheSpecifiedMemory(): Unit = runBlocking {
        val instance = Linker().instantiate(
            module(
                $$"""
                (module
                  (memory $first (data "\ff\00"))
                  (memory $second 1)
                  (data $passive "\2a" "\00")
                  (data (memory $second) (offset i32.const 4) "\03")
                  (func (export "run") (result i32)
                    (memory.init $second $passive (i32.const 0) (i32.const 0) (i32.const 2))
                    data.drop $passive
                    i32.const 0 i32.const 0 i32.const 2 memory.copy $first $second
                    i32.const 2 i32.const 0 i32.const 2 memory.fill $first
                    (i32.add (i32.load $first (i32.const 0))
                             (i32.load8_u $second offset=0x4 (i32.const 0)))))
                """,
            ),
        )
        assertEquals(listOf(Value.I32(45)), instance.invoke("run"))
    }

    @Test
    fun typedReferencesAndTagsUseTheDeclaredTypeIndices(): Unit = runBlocking {
        val instance = Linker().instantiate(
            module(
                $$"""
                (module
                  (type $answer (func (result i32)))
                  (tag (export "event") (param i32))
                  (func $f (type $answer) i32.const 42)
                  (table 1 (ref $answer) (ref.func $f))
                  (func (export "run") (result i32)
                    (local $f (ref null $answer))
                    (local.set $f (table.get (i32.const 0)))
                    (call_ref $answer (ref.as_non_null (local.get $f)))))
                """,
            ),
        )
        assertEquals(1, instance.exportedTag("event")?.type?.params?.size)
        assertEquals(listOf(Value.I32(42)), instance.invoke("run"))
    }

    @Test
    fun tableOperationsRetainFunctionReferencesAndIndirectSignatures(): Unit = runBlocking {
        val instance = Linker().instantiate(
            module(
                $$"""
                (module
                  (table $first funcref (elem $dec))
                  (table $second 2 funcref)
                  (elem $passive func $inc)
                  (func $inc (param i32) (result i32) (i32.add (local.get 0) (i32.const 1)))
                  (func $dec (param i32) (result i32) (i32.sub (local.get 0) (i32.const 1)))
                  (func (export "run") (result i32)
                    i32.const 0 i32.const 0 i32.const 1 table.init $second $passive
                    elem.drop $passive
                    i32.const 1 i32.const 0 i32.const 1 table.copy $second $first
                    i32.const 40 i32.const 0 call_indirect $second (param i32) (result i32)
                    i32.const 1 call_indirect 1 (param i32) (result i32)
                    table.size $second i32.add))
                """,
            ),
        )
        assertEquals(listOf(Value.I32(42)), instance.invoke("run"))
    }
}

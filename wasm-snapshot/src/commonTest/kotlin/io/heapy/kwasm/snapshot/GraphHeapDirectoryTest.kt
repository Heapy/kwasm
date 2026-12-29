package io.heapy.kwasm.snapshot

import io.heapy.kwasm.GuestThreads
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.ThreadProgress
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.sha256
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class GraphHeapDirectoryTest {
    @Test
    fun aSuspendedImportMustResumeInTheMemberWithTheSavedCode(): Unit = runBlocking {
        fun module(source: String) = Module.decode(
            WatComposer.compose(source), features = ModuleFeatures(stackSwitching = true, threads = true),
        )
        val modules = listOf(
            module("""(module (tag)
                (func (result i32) suspend 0 i32.const 5))"""),
            module("""(module
                (type (func (result i32))) (type (cont 0))
                (import "origin" "read" (func (type 0)))
                (import "origin" "pause" (tag))
                (elem declare func 0)
                (global (mut (ref null 1)) ref.null 1)
                (func (export "park")
                  block (result (ref 1))
                    ref.func 0 cont.new 1 resume 1 (on 0 0)
                    unreachable
                  end
                  global.set 0))"""),
        )
        fun imports(index: Int, members: List<Instance>) = if (index == 0) ResolvedImports() else
            ResolvedImports(functions = listOf(members[0].functionAddress(0)), tags = members[0].tags)
        val group = GuestThreads()
        try {
            for ((i, module) in modules.withIndex()) Instance(group.store, module, imports(i, group.instances))
            val task = group.start(group.instances[1], "park")
            assertEquals(ThreadProgress.Complete, group.run())
            group.takeResult(task)
            val bytes = ThreadSnapshot.capture(group)
            ThreadSnapshot.restore(bytes, modules, link = ::imports).close()
            // The final member has one continuation and no other nodes, tasks or host state.
            val payload = bytes.copyOf(bytes.size - 32)
            val member = payload.size - 8 // saved frame owner, then the empty thread count
            assertContentEquals(ByteArray(8), payload.copyOfRange(member, payload.size))
            fun changed(id: Byte): ByteArray {
                payload[member] = id
                return payload + sha256(payload)
            }
            val unknown = assertFailsWith<SnapshotFormatException> {
                ThreadSnapshot.restore(changed(2), modules, link = ::imports)
            }
            assertContains(unknown.message.orEmpty(), "unknown frame member")
            val imported = assertFailsWith<SnapshotStateException> {
                ThreadSnapshot.restore(changed(1), modules, link = ::imports)
            }
            assertContains(imported.message.orEmpty(), "non-local function")
        } finally {
            group.close()
        }
    }

    @Test
    fun onlyAGraphCanUseTheMemberIndexAndEveryByteIsChecked(): Unit = runBlocking {
        val group = GuestThreads()
        try {
            fun member(source: String) = Instance(
                group.store, Module.decode(WatComposer.compose(source)), ResolvedImports(),
            )
            member("(module (type (array i32)))")
            val local = member("(module (type (struct (field i32))) (global (ref 0) i32.const 5 struct.new 0))")
            val limits = SnapshotLimits()
            fun codec() = ComponentCodec(group.instances, group.store, limits)
            val bytes = group.store.withThreadCapture(group) { codec().encode(1, it.member(1)) }
            val owner = sectionPayloadOffset(bytes, 9) + 5 // node count and kind
            assertContentEquals(byteArrayOf(1, 0, 0), bytes.copyOfRange(owner, owner + 3))
            assertEquals(1, codec().decode(1, bytes).instance.globals().size)
            val single = assertFailsWith<SnapshotFormatException> {
                SnapshotBinary.decode(bytes, null, limits, local.module)
            }
            assertContains(single.message.orEmpty(), "non-zero reserved fields")
            for (byte in 0..2) {
                val unknown = bytes.copyOf().apply { this[owner + byte] = 2 }
                val failure = assertFailsWith<SnapshotFormatException> { codec().decode(1, unknown) }
                assertContains(failure.message.orEmpty(), "unknown member")
            }
            val other = bytes.copyOf().apply { this[owner] = 0 }
            val mismatch = assertFailsWith<SnapshotFormatException> { codec().decode(1, other) }
            assertContains(mismatch.message.orEmpty(), "invalid struct type")
        } finally {
            group.store.cancel()
        }
    }
}

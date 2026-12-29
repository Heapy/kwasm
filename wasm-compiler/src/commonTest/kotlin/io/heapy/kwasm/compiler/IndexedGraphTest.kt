package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.snapshot.ThreadSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class IndexedGraphTest {
    private val types = """
        (type @get (func (result i32)))
        (type @node (struct (field i32) (field (ref @get))))
        (type @links (array (mut (ref null @node))))
    """.trimIndent()
    private fun guest(text: String) = Module.decode(
        WatComposer.compose(text.trimIndent().replace('@', '$')), features = ModuleFeatures(threads = true),
    )

    // The writer owns the node and its function. The caller owns the array and numbers the types differently.
    private val modules = listOf(
        guest("""
            (module
              $types
              (elem declare func @value)
              (func @value (type @get) i32.const 77)
              (func @write (param (ref @links) i32 (ref @node))
                local.get 0 local.get 1 local.get 2 array.set @links)
              (func @read (param (ref @links) i32) (result (ref null @node))
                local.get 0 local.get 1 array.get @links)
              (func (export "fill") (param (ref @links)) (result (ref null @node))
                local.get 0 i32.const 0 i32.const 19 ref.func @value struct.new @node call @write
                local.get 0 i32.const 0 call @read))
        """),
        guest("""
            (module
              (type @padding (array i32))
              $types
              (import "writer" "fill" (func @fill (param (ref @links)) (result (ref null @node))))
              (global @data (ref @links) (array.new_default @links (i32.const 1)))
              (global @saved (mut (ref null @node)) ref.null @node)
              (func (export "save") global.get @data call @fill global.set @saved)
              (func (export "check") (result i32 i32 i32) (local @next (ref @node))
                global.get @data i32.const 0 array.get @links ref.as_non_null local.tee @next
                global.get @saved ref.eq
                local.get @next struct.get @node 0
                local.get @next struct.get @node 1 call_ref @get))
        """),
    )

    @Test
    fun writeIntoForeignArrayPreservesOwnerFunctionAndAliasOnColdRestore(): Unit = runBlocking {
        fun link(index: Int, members: List<Instance>) = if (index == 0) ResolvedImports() else
            ResolvedImports(functions = listOf(members.first().functionAddress(3)))
        val limits = SnapshotLimits(maxHeapObjects = 2)
        suspend fun run(stepped: Boolean, stores: Boolean): ByteArray {
            val store = Store(settings.copy(listener = if (stepped) StepInterpreter else null))
            try {
                if (!stepped) store.enableIndexedAccess(stores)
                store.enableRegionProfiling(modules.first())
                val group = GuestThreads(store)
                Instance(store, modules.first(), ResolvedImports())
                val caller = Instance(store, modules.last(), link(1, group.instances))
                val writing = group.start(caller, "save")
                assertEquals(ThreadProgress.Complete, group.run())
                assertEquals(emptyList(), group.takeResult(writing))
                fun hits(tier: RegionTier) = store.regionProfile()!!.regions.filter { it.tier == tier }.sumOf { it.completed }
                assertEquals(if (stepped) 0L else 1L, hits(RegionTier.Indexed))
                assertEquals(if (stores) 1L else 0L, hits(RegionTier.IndexedStore))

                val checking = group.start(caller, "check")
                val image = ThreadSnapshot.capture(group, limits)
                val cold = ThreadSnapshot.restore(image, modules, settings, limits = limits, link = ::link)
                try {
                    assertContentEquals(image, ThreadSnapshot.capture(cold, limits))
                    for (g in listOf(group, cold)) {
                        val (writer, reader) = g.instances
                        val array = assertNotNull((reader.globals[0].value as Value.Ref.Gc).value)
                        val saved = assertNotNull((reader.globals[1].value as Value.Ref.Gc).value)
                        assertTrue(array.belongsTo(reader) && saved.belongsTo(writer))
                        assertSame(saved, (array[0] as Value.Ref.Gc).value)
                        assertEquals(Value.Ref.Func(0, writer), saved[1])
                        assertEquals(ThreadProgress.Complete, g.run())
                        assertEquals(i32(1, 19, 77), g.takeResult(checking))
                    }
                    assertEquals(store.fuel, cold.store.fuel)
                } finally {
                    cold.store.cancel()
                }
                return image
            } finally {
                store.cancel()
            }
        }
        val reference = run(true, false)
        assertContentEquals(reference, run(false, false))
        assertContentEquals(reference, run(false, true))
    }
}

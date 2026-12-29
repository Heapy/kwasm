package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.snapshot.SnapshotLimits
import io.heapy.kwasm.snapshot.ThreadSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class GraphOwnershipTest {
    @Test
    fun anObjectFromAnotherStoreWithTheSameModuleIsStillOutsideTheGroup(): Unit = runBlocking {
        val module = threaded("""
            (module
              (type @box (struct (field i32)))
              (func (export "make") (result (ref @box)) i32.const 77 struct.new @box)
              (func (export "read") (param (ref @box)) (result i32) local.get 0 struct.get @box 0))
        """)
        val external = Store()
        val group = GuestThreads()
        try {
            val value = Instance(external, module, ResolvedImports()).invoke("make")
            val local = Instance(group.store, module, ResolvedImports())
            val task = group.start(local, "read", value)
            assertFailsWith<SnapshotStateException> { ThreadSnapshot.capture(group) }
            assertEquals(ThreadProgress.Complete, group.run())
            assertEquals(listOf(Value.I32(77)), group.takeResult(task))
        } finally {
            external.cancel()
            group.store.cancel()
        }
    }

    @Test
    fun anImportedContinuationAndExceptionKeepTheirDefiningMember(): Unit = runBlocking {
        fun module(source: String) = Module.decode(
            WatComposer.compose(source.trimIndent().replace('@', '$')),
            features = ModuleFeatures(stackSwitching = true, threads = true),
        )
        val modules = listOf(
            module("""
                (module
                  (type @producer (func (result i32)))
                  (type @k (cont @producer))
                  (tag @failure (param i32))
                  (func @value (type @producer) i32.const 77)
                  (elem declare func @value)
                  (func (export "make") (result exnref (ref @k))
                    (block (result exnref)
                      (try_table (catch_all_ref 0) (throw @failure (i32.const 11)))
                      unreachable)
                    ref.func @value cont.new @k)
                  (func (export "observe") (param exnref) (result i32)
                    (block (result i32)
                      (try_table (catch @failure 0) (throw_ref (local.get 0)))
                      unreachable)))
            """),
            module("""
                (module
                  (type @padding (array (mut i32)))
                  (type @producer (func (result i32)))
                  (type @k (cont @producer))
                  (import "origin" "make" (func @make (result exnref (ref @k))))
                  (import "origin" "observe" (func @observe (param exnref) (result i32)))
                  (tag @unrelated (param i32))
                  (global @error (mut exnref) ref.null exn)
                  (global @saved (mut (ref null @k)) ref.null @k)
                  (func (export "save")
                    call @make global.set @saved global.set @error)
                  (func (export "use") (result i32 i32)
                    global.get @error call @observe
                    global.get @saved resume @k))
            """),
        )
        fun imports(index: Int, members: List<Instance>) = if (index == 0) ResolvedImports() else
            ResolvedImports(functions = listOf(members[0].functionAddress(1), members[0].functionAddress(2)))
        val group = GuestThreads()
        try {
            Instance(group.store, modules[0], ResolvedImports())
            val second = Instance(group.store, modules[1], imports(1, group.instances))
            val task = group.start(second, "save")
            assertEquals(ThreadProgress.Complete, group.run())
            assertEquals(emptyList(), group.takeResult(task))
            val image = ThreadSnapshot.capture(group)
            val fresh = ThreadSnapshot.restore(image, modules, link = ::imports)
            try {
                assertContentEquals(image, ThreadSnapshot.capture(fresh))
                for (run in listOf(group, fresh)) {
                    val id = run.start(run.instances[1], "use")
                    assertEquals(ThreadProgress.Complete, run.run())
                    assertEquals(listOf(Value.I32(11), Value.I32(77)), run.takeResult(id))
                }
                assertContentEquals(ThreadSnapshot.capture(group), ThreadSnapshot.capture(fresh))
            } finally {
                fresh.store.cancel()
            }
        } finally {
            group.store.cancel()
        }
    }

    @Test
    fun aCycleThroughAnotherMembersArrayAndReturnedValueIsBilledOnce(): Unit = runBlocking {
        val modules = listOf(
            threaded("""
                (module
                  (type @node (struct (field (mut anyref)) (field funcref)))
                  (global @root (mut (ref null @node)) ref.null @node)
                  (func @f)
                  (elem declare func @f)
                  (func (export "make") (result (ref @node))
                    ref.null any ref.func @f struct.new @node global.set @root
                    global.get @root ref.as_non_null))
            """),
            threaded("""
                (module
                  (type @links (array (mut anyref)))
                  (type @node (struct (field (mut anyref)) (field funcref)))
                  (type @other (struct (field (ref @node)) (field funcref) (field funcref)))
                  (import "origin" "make" (func @make (result (ref @node))))
                  (global @peer (mut (ref null @other)) ref.null @other)
                  (func @g)
                  (elem declare func @g)
                  (func (export "connect") (result (ref @node)) (local @root (ref @node))
                    call @make local.tee @root
                    local.get @root ref.func @g local.get @root struct.get @node 1
                    struct.new @other global.set @peer
                    global.get @peer array.new_fixed @links 1 struct.set @node 0
                    local.get @root))
            """),
        )
        fun imports(index: Int, members: List<Instance>) = if (index == 0) ResolvedImports() else
            ResolvedImports(functions = listOf(members[0].functionAddress(1)))
        val limits = SnapshotLimits(maxHeapObjects = 3, maxHeapValues = 6)
        val group = GuestThreads()
        try {
            Instance(group.store, modules[0], ResolvedImports())
            val second = Instance(group.store, modules[1], imports(1, group.instances))
            val task = group.start(second, "connect")
            assertEquals(ThreadProgress.Complete, group.run())
            val image = ThreadSnapshot.capture(group, limits)
            for (lower in listOf(limits.copy(maxHeapObjects = 2), limits.copy(maxHeapValues = 5))) {
                assertFailsWith<SnapshotStateException> { ThreadSnapshot.capture(group, lower) }
                assertFailsWith<SnapshotFormatException> {
                    ThreadSnapshot.restore(image, modules, limits = lower, link = ::imports)
                }
            }
            val fresh = ThreadSnapshot.restore(image, modules, limits = limits, link = ::imports)
            try {
                assertContentEquals(image, ThreadSnapshot.capture(fresh, limits))
                for (run in listOf(group, fresh)) {
                    val (a, b) = run.instances
                    fun node(value: Value) = assertNotNull((value as Value.Ref.Gc).value)
                    val root = node(a.globals.single().value)
                    val peer = node(b.globals.single().value)
                    val array = node(root[0])
                    assertSame(root, node(run.takeResult(task)!!.single()))
                    assertSame(peer, node(array[0]))
                    assertSame(root, node(peer[0]))
                    assertTrue(root.belongsTo(a) && array.belongsTo(b) && peer.belongsTo(b))
                    assertEquals(Value.Ref.Func(0, a), root[1])
                    assertEquals(Value.Ref.Func(1, b), peer[1])
                    assertEquals(root[1], peer[2])
                    val stats = run.store.gcHeapStats()
                    assertEquals(2, stats.structs)
                    assertEquals(1, stats.arrays)
                }
            } finally {
                fresh.store.cancel()
            }
        } finally {
            group.store.cancel()
        }
    }
}

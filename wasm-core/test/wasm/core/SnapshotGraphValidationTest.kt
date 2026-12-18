package io.heapy.kwasm

import io.heapy.kwasm.binary.AnyRefType
import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SnapshotGraphValidationTest {
    private val module = ModuleBuilder().apply {
        types += StructType(listOf(FieldType(StorageType.Value(AnyRefType), Mutability.VAR)))
    }.build(ByteArray(0)).also(ModuleValidator::validate)
    private val instance = Instance(module)

    private fun snapshot(vararg values: Value) = RuntimeStoreSnapshot(
        RuntimeInstanceSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
        values.toList(), emptyList(), null, 0, 1,
    )

    private fun link(child: Value) = Value.Ref.Gc(
        StructObject(null, 0, GcStructFields(module.types[0] as StructType).apply { this[0] = child }),
    )

    @Test
    fun deepFailureKeepsTheRootAndLastEdgeInABoundedMessage() {
        var root = link(Value.Ref.Extern(42))
        repeat(512) { root = link(root) }
        val error = assertFailsWith<SnapshotStateException> {
            instance.rebindAndValidateSnapshotGraph(snapshot(Value.I32(0), root))
        }
        val message = error.message.orEmpty()
        assertContains(message, "value stack slot 1")
        assertContains(message, "field 0 has (ref null extern)")
        assertTrue(message.length < 512, "diagnostic length was ${message.length}")
    }

    @Test
    fun cyclesAndAliasesReachEveryNodeIncludingBoxedGuestRoots() {
        val tail = link(Value.NULL_GC)
        val nodes = mutableListOf(tail)
        repeat(2_048) { nodes.add(link(nodes.last())) }
        val root = nodes.last()
        val tailFields = (tail.value as StructObject).fields
        tailFields[0] = root
        val boxed = root.externalizeAny()
        instance.rebindAndValidateSnapshotGraph(snapshot(boxed, boxed, boxed))
        nodes.forEach { assertTrue(it.value!!.belongsTo(instance)) }
        assertSame(root, tailFields[0])
    }

    @Test
    fun leavesAreStillValidatedAtTheirFirstLocation() {
        val vector = assertFailsWith<SnapshotStateException> {
            instance.rebindAndValidateSnapshotGraph(snapshot(Value.I64(1), Value.V128(ByteArray(15))))
        }
        assertContains(vector.message.orEmpty(), "value stack slot 1 has a v128 payload of 15 bytes")
        val invalid = assertFailsWith<SnapshotStateException> {
            instance.rebindAndValidateSnapshotGraph(snapshot(Value.Ref.Func(5)))
        }
        assertContains(invalid.message.orEmpty(), "value stack slot 0 refers to function 5")
        val foreign = link(Value.NULL_GC)
        foreign.value!!.owner = Instance(module).gcOwner
        val wrongOwner = assertFailsWith<SnapshotStateException> {
            instance.rebindAndValidateSnapshotGraph(snapshot(foreign.externalizeAny()))
        }
        assertContains(wrongOwner.message.orEmpty(), "value stack slot 0 externalized guest reference")
    }
}

package io.heapy.kwasm

import io.heapy.kwasm.binary.FieldType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.Fusion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking

class FieldPathTest {
    private val any = RefType(HeapType.Any, nullable = true)
    private val ref = RefType(HeapType.Index(0), nullable = true)
    private val program = validatedModule {
        types += StructType(listOf(
            FieldType(StorageType.Value(any), Mutability.VAR),
            FieldType(StorageType.I8, Mutability.VAR),
            FieldType(StorageType.Value(ValType.F64), Mutability.VAR),
        ))
        types += FuncType(listOf(any), listOf(ValType.I32))
        types += FuncType(listOf(any), listOf(ValType.F64))
        fun path(hops: Int, field: Instr.StructGet) = buildList {
            add(Instr.LocalGet(0))
            repeat(hops) {
                add(Instr.RefCast(ref))
                add(Instr.StructGet(0, 0))
            }
            add(Instr.RefCast(ref))
            add(field)
        }
        val byte = Instr.StructGet(0, 1, Instr.PackedExtension.Signed)
        functions += Function(1, emptyList(), path(1, byte))
        functions += Function(2, emptyList(), path(1, Instr.StructGet(0, 2)))
        functions += Function(1, emptyList(), path(4, byte))
    }

    @Test
    fun eachCallReadsTheCurrentFieldsAndOnlyTheFinalResultReachesTheStack(): Unit = runBlocking {
        for (canonical in listOf(false, true)) {
            val guest = I32Fixtures.instance(program, StoreConfig(canonicalizeNaNs = canonical))
            val store = guest.store
            val node = guest.newStruct(0, defaults = true)
            val root = guest.newStruct(0, defaults = true)
            val args = listOf(Value.Ref.Gc(root))
            node[0] = Value.Ref.Gc(node)
            node[1] = Value.I32(255)
            val bits = 0x7ff8_1234_5678_9abcL
            node[2] = Value.F64(Double.fromBits(bits))
            root[0] = Value.Ref.Gc(node)
            for ((function, length) in listOf(0 to 5, 1 to 5, 2 to 7)) {
                val plan = store.code.planFor(program.functions[function].body)
                assertEquals(Fusion.encode(Fusion.FIELD_PATH, length), assertNotNull(plan.fusions)[0])
            }
            assertEquals(listOf(Value.I32(-1)), guest.invokeFunction(0, args))
            assertEquals(listOf(Value.I32(-1)), guest.invokeFunction(2, args))
            val value = guest.invokeFunction(1, args).single() as Value.F64
            assertEquals(if (canonical) 0x7ff8_0000_0000_0000L else bits, value.v.toRawBits())
            root[1] = Value.I32(17)
            root[0] = Value.Ref.Gc(root)
            assertEquals(listOf(Value.I32(17)), guest.invokeFunction(0, args))
            store.cancel()
        }
    }

    @Test
    fun failedCastsAndNullReceiversTrapAtTheSameMemberForEveryFuelPrefix(): Unit = runBlocking {
        val unit = InstructionCostTable { 1L }
        for (fuel in 0L..6L) for (fault in 1..4) for (costs in listOf(null, unit)) {
            val config = StoreConfig(fuelEnabled = true, initialFuel = fuel, instructionCosts = costs)
            val guest = I32Fixtures.instance(program, config)
            val invalid = if (fault % 2 == 0) Value.NULL_GC else Value.Ref.I31(13)
            val arg = if (fault <= 2) invalid else Value.Ref.Gc(guest.newStruct(0, defaults = true).apply {
                this[0] = invalid
            })
            val trap = assertFailsWith<WasmTrap> { guest.invokeFunction(0, listOf(arg)) }
            val kind = when {
                fuel <= fault -> TrapKind.OUT_OF_FUEL
                fault % 2 == 0 -> TrapKind.NULL_REFERENCE
                else -> TrapKind.CAST_FAILURE
            }
            assertEquals(kind, trap.kind, "fuel=$fuel fault=$fault")
            if (fuel > fault) assertEquals(fault, trap.guestStack.single().instructionIndex)
            assertEquals(maxOf(0L, fuel - fault - 1), guest.store.fuel)
            guest.store.cancel()
        }
    }
}

package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.scalarAccess
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class RegisterDifferentialTest {
    @Test
    fun mixedExpressionsAndEdgesMatchSingleStepping(): Unit = runBlocking {
        checkMixedPrograms(0 until 64)
    }

    @Test
    fun globalUpdatesWithMixedJoinsAndFaultsMatchSingleStepping(): Unit = runBlocking {
        checkGlobalPrograms(0 until 64)
    }

    @Test
    fun arithmeticChainsMatchSingleSteppingOnEitherOperand(): Unit = runBlocking {
        checkArithmeticChains(0 until 64)
    }

    @Test
    fun integerLiteralsAndRepeatedOperandsSurviveLocalWritesAndJoins(): Unit = runBlocking {
        checkIntegerExpressions(0 until 64)
    }

    @Test
    fun loadChainsMatchSingleSteppingIncludingFaultsAfterAStore(): Unit = runBlocking {
        checkLoadChains(0 until 64)
    }

    @Test
    fun independentArithmeticAfterALoadPreservesBothInputs(): Unit = runBlocking {
        checkLoadExpressions(0 until 64)
    }
}

private val scalars = listOf(ValType.I32, ValType.I64, ValType.F32, ValType.F64)
private val operators = (0x45..0xc4).map { Numeric(it) } + List(8) { Numeric((it shl 8) or 0xfc) }
private val pure = operators.filterNot { it.mayTrap }.groupBy { it.input }
private val binary = operators.filter { !it.mayTrap && it.arity == 2 }.groupBy { it.input }

internal suspend fun checkMixedPrograms(seeds: IntRange): Unit = compareNumericPrograms(seeds) { mixedProgram(false) }

internal suspend fun checkGlobalPrograms(seeds: IntRange): Unit = compareNumericPrograms(seeds) { mixedProgram(true) }

internal suspend fun checkArithmeticChains(seeds: IntRange): Unit = compareNumericPrograms(seeds, Random::arithmeticChain)

internal suspend fun checkLoadChains(seeds: IntRange): Unit = compareNumericPrograms(seeds, Random::loadChain)

internal suspend fun checkLoadExpressions(seeds: IntRange): Unit = compareNumericPrograms(seeds, Random::loadExpression)

internal suspend fun checkIntegerExpressions(seeds: IntRange): Unit = compareNumericPrograms(seeds, Random::integerProgram)

/** Reinterpret every floating result so equality checks include signed zero and NaN payloads. */
private suspend fun compareNumericPrograms(seeds: IntRange, generate: Random.() -> Module) {
    val config = StoreConfig(fuelEnabled = true, initialFuel = 10_000)
    val scalar = config.copy(instructionCosts = InstructionCostTable { 1L })
    for (seed in seeds) {
        val random = Random(seed)
        val module = random.generate()
        val guest = instance(module, config)
        val reference = instance(module, scalar)
        try {
            val arguments = buildList {
                repeat(2) {
                    add(Value.I32(random.nextInt()))
                    add(Value.I64(random.nextLong()))
                    add(Value.F32(random.nextInt(-8, 9) * 0.25f))
                    add(Value.F64(random.nextInt(-8, 9) * 0.25))
                }
                add(Value.I32(random.nextInt(1, 7)))
            }
            val context = "seed=$seed"
            val expected = try {
                reference.invokeFunction(0, arguments)
            } catch (trap: WasmTrap) {
                val actual = assertFailsWith<WasmTrap>(context) { guest.invokeFunction(0, arguments) }
                assertEquals(trap.kind, actual.kind, context)
                assertEquals(trap.guestStack, actual.guestStack, context)
                null
            }
            if (expected != null) assertEquals(expected, guest.invokeFunction(0, arguments), context)
            assertEquals(reference.store.fuel, guest.store.fuel, context)
            assertEquals(1, guest.store.code.registers.programs, context)
            for (i in module.globals.indices) {
                val value = reference.globals[i].value
                val actual = guest.globals[i].value
                when (value) {
                    is Value.F32 -> assertEquals(value.v.toRawBits(), (actual as Value.F32).v.toRawBits(), context)
                    is Value.F64 -> assertEquals(value.v.toRawBits(), (actual as Value.F64).v.toRawBits(), context)
                    else -> assertEquals(value, actual, context)
                }
            }
            if (module.memories.isNotEmpty()) {
                assertContentEquals(reference.memories.single().load(0, 72), guest.memories.single().load(0, 72), context)
            }
        } finally {
            reference.store.cancel()
            guest.store.cancel()
        }
    }
}

private fun Random.arithmeticChain(): Module {
    val start = nextInt(scalars.size)
    return chain(scalars[start], mutableListOf(LocalGet(start)))
}

/** Concentrate on identities, absorbing operands and shifts just beyond the machine width. */
private fun Random.integerProgram(): Module {
    val literals = longArrayOf(0, -1, 1, -32, 32, -64, 64, 1L shl 32, 0xffff_ffff, Long.MIN_VALUE)
    fun slot(type: ValType) = scalars.indexOf(type) + if (nextBoolean()) 0 else scalars.size
    val loop = buildList {
        repeat(nextInt(8, 24)) {
            val wide = nextBoolean()
            val type = if (wide) ValType.I64 else ValType.I32
            fun literal(): Instr {
                val value = literals.random(this@integerProgram)
                return if (wide) Instr.I64Const(value) else I32Const(value.toInt())
            }
            val lhs = slot(type)
            val left = if (nextBoolean()) LocalGet(lhs) else literal()
            val right = when (nextInt(3)) {
                0 -> LocalGet(lhs)
                1 -> LocalGet(slot(type))
                else -> literal()
            }
            add(left)
            if (nextBoolean()) {
                add(literal())
                add(LocalSet(lhs))
            }
            add(right)
            val op = binary.getValue(type).random(this@integerProgram)
            add(op)
            if (op.result == ValType.I32 && nextBoolean()) {
                add(Instr.If(BlockType.Single(type), listOf(LocalGet(slot(type))), listOf(literal())))
                add(LocalSet(slot(type)))
            } else add(LocalSet(slot(op.result)))
        }
        add(LocalGet(8))
        add(I32Const(1))
        add(Numeric(0x6b))
        add(LocalTee(8))
        add(Instr.BrIf(0))
    }
    return validatedModule {
        val pair = listOf(ValType.I32, ValType.I64)
        types += FuncType(scalars + scalars + ValType.I32, pair + pair)
        functions += Function(0, emptyList(), listOf(
            Instr.Loop(BlockType.Empty, loop), LocalGet(0), LocalGet(1), LocalGet(4), LocalGet(5),
        ))
    }
}

/** Place a pointer at a small unaligned address and arbitrary bits at its destination. */
private fun Random.loadChain(): Module {
    val pointer = when (nextInt(8)) {
        0 -> -1
        1 -> 65_532
        else -> 64
    }
    val setup = listOf(
        LocalGet(8), I32Const(pointer), Instr.Store(0x36, 0, 1u),
        I32Const(64), LocalGet(1), Instr.Store(0x37, 0, 0u),
    )
    val code = mutableListOf<Instr>()
    if (nextBoolean()) {
        code += LocalGet(8)
        code += Instr.Load(0x28, 0, if (nextInt(8) == 0) 65_535u else 1u)
    } else code += I32Const(pointer)
    val op = nextInt(0x28, 0x36)
    val type = checkNotNull(scalarAccess(op)).type
    val offset = when (nextInt(8)) {
        0 -> 65_536uL
        1 -> Int.MAX_VALUE.toULong()
        2 -> nextInt(1, 4).toULong()
        else -> 0uL
    }
    code += Instr.Load(op, 0, offset)
    if (nextBoolean()) code += LocalTee(scalars.indexOf(type))
    return chain(type, code, setup)
}

/** Keep a load result live across an independent chain of one or two operations. */
private fun Random.loadExpression(): Module {
    val setup = listOf(LocalGet(8), LocalGet(1), Instr.Store(0x37, 0, 0u))
    val opcode = nextInt(0x28, 0x36)
    val access = checkNotNull(scalarAccess(opcode))
    val input = access.type
    val type = if (input == ValType.I32) ValType.I64 else input
    val slot = scalars.indexOf(type)
    fun operand() = LocalGet(if (nextBoolean()) slot else slot + scalars.size)
    // Avoid creating a second NaN through zero divided by zero.
    val operations = binary.getValue(type).filter { it.result == type && it.opcode != 0x95 && it.opcode != 0xa3 }
    val code = mutableListOf<Instr>()
    val address = when (nextInt(12)) {
        0 -> I32Const(-1)
        1 -> I32Const(65_536 - access.width)
        2 -> I32Const(65_535)
        else -> LocalGet(8)
    }
    code += address
    code += Instr.Load(opcode, 0, if (nextInt(8) == 0) 1u else 0u)
    if (input == ValType.I32) code += Numeric(if (nextBoolean()) 0xac else 0xad)
    else {
        code.add(if (nextBoolean()) 0 else code.size, operand())
        code += operations.random(this)
    }
    if (nextInt(8) == 0) code += LocalTee(slot)
    code += operand()
    code += operand()
    code += operations.random(this)
    if (nextBoolean()) {
        code += operand()
        code += operations.random(this)
    }
    code += operations.random(this)
    return chain(type, code, setup)
}

/** Build a typed expression from the inside out. A prepended operand survives the whole subexpression. */
private fun Random.chain(input: ValType, expression: MutableList<Instr>, setup: List<Instr> = emptyList()): Module {
    var type = input
    repeat(nextInt(5, 24)) {
        val op = pure.getValue(type).random(this)
        if (op.arity == 2) {
            val operand = when {
                type != ValType.I32 || nextBoolean() -> LocalGet(scalars.indexOf(type) + scalars.size)
                nextBoolean() -> I32Const(nextInt(-32768, 32768))
                else -> I32Const(nextInt())
            }
            expression.add(if (nextBoolean()) 0 else expression.size, operand)
        }
        expression += op
        type = op.result
    }
    if (type == ValType.F32 || type == ValType.F64) {
        val bits = Numeric(if (type == ValType.F32) 0xbc else 0xbd)
        expression += bits
        type = bits.result
    }
    return validatedModule {
        types += FuncType(scalars + scalars + ValType.I32, listOf(type))
        if (setup.isNotEmpty()) memories += Memory(MemoryType(Limits(1u, 1u)))
        functions += Function(0, emptyList(), setup + Instr.Loop(BlockType.Single(type), expression))
    }
}

private fun Random.mixedProgram(useGlobals: Boolean): Module {
    val params = scalars + scalars
    val counter = params.size
    fun slot(type: ValType) = scalars.indexOf(type) + if (nextBoolean()) 0 else scalars.size
    // Keep the first four values in locals. Move the second bank to globals
    // without changing the random operator sequence or the loop's control flow.
    fun global(index: Int) = useGlobals && index >= scalars.size
    fun read(index: Int) = if (global(index)) Instr.GlobalGet(index - scalars.size) else LocalGet(index)
    fun write(index: Int) = if (global(index)) Instr.GlobalSet(index - scalars.size) else LocalSet(index)
    val loop = buildList {
        add(LocalSet(2))
        add(LocalSet(1))
        // A taken branch drops this prefix and moves two arguments over it.
        add(LocalGet(0))
        repeat(nextInt(6, 16)) {
            val op = operators.random(this@mixedProgram)
            val input = slot(op.input)
            add(read(input))
            if (nextBoolean()) {
                add(read(input xor scalars.size))
                add(write(input))
            }
            if (op.arity == 2) add(read(slot(op.input)))
            add(op)
            val destination = slot(op.result)
            when (nextInt(4)) {
                0 -> {
                    add(read(destination))
                    add(if (nextBoolean()) I32Const(0) else LocalGet(0))
                    add(Instr.SelectT(listOf(op.result)))
                }
                1 -> {
                    if (global(destination)) {
                        add(write(destination))
                        add(read(destination))
                    } else add(LocalTee(destination))
                    add(LocalGet(0))
                    add(Instr.If(BlockType.Empty, listOf(read(slot(op.result)), write(destination)), emptyList()))
                }
            }
            add(write(destination))
        }
        add(LocalGet(1))
        add(LocalGet(2))
        // Only this decrement writes the positive counter. Zero exits the enclosing block.
        add(LocalGet(counter))
        add(I32Const(1))
        add(Numeric(0x6b))
        add(LocalTee(counter))
        add(Instr.BrTable(intArrayOf(1), 0))
    }
    return validatedModule {
        val pair = listOf(ValType.I64, ValType.F32)
        val bits = listOf(ValType.I32, ValType.I64, ValType.I32, ValType.I64)
        types += FuncType(params + ValType.I32, bits + bits)
        types += FuncType(pair, pair)
        types += FuncType(emptyList(), pair)
        if (useGlobals) {
            val zeros = listOf(I32Const(0), Instr.I64Const(0), Instr.F32Const(0f), Instr.F64Const(0.0))
            for ((i, type) in scalars.withIndex()) globals += Global(GlobalType(type, Mutability.VAR), listOf(zeros[i]))
        }
        functions += Function(0, emptyList(), buildList {
            if (useGlobals) for (i in scalars.indices) {
                add(LocalGet(i + scalars.size))
                add(Instr.GlobalSet(i))
            }
            add(Instr.Block(BlockType.TypeIndex(2), listOf(LocalGet(1), LocalGet(2), Instr.Loop(BlockType.TypeIndex(1), loop))))
            add(LocalSet(2))
            add(LocalSet(1))
            for ((i, type) in params.withIndex()) {
                add(read(i))
                if (type == ValType.F32) add(Numeric(0xbc))
                if (type == ValType.F64) add(Numeric(0xbd))
            }
        })
    }
}

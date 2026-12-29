package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator
import io.heapy.kwasm.binary.scalarAccess

/**
 * Select adjacent rows after shared SSA optimization. For a forwarded operand the SSA name
 * must match and its physical slot must die here. No other edge can enter the second row.
 * Superinstructions have priority. The accumulator forwards the remaining edges between rows.
 */
internal fun ScalarGraph.scheduleChains(accumulator: Boolean, superinstructions: Boolean) {
    var previous = -1
    for (index in rows.indices) {
        val row = rows[index]
        if (row.entry != null) previous = -1
        if (row.omitted) continue
        val before = previous
        previous = -1
        if (superinstructions && !recursive) {
            if (row.opcode == ScalarOp.MOVE && row.destination < locals) {
                previous = index
                continue
            }
            if (before >= 0 && rows[before].opcode == ScalarOp.MOVE && row.target != null) {
                val copy = rows[before]
                if (copy.scope === row.scope && row.target.address in 0 until index &&
                    (row.operation == ScalarOp.IF_TRUE || row.operation == ScalarOp.IF_FALSE)
                ) {
                    // This copy is still observable on both paths. Preserve the branch's
                    // original PC, cost and recovery map, including the updated local.
                    val test = if (row.opcode == ScalarOp.IF_TRUE) RegisterOp.WHEN_NONZERO else RegisterOp.WHEN_ZERO
                    row.operation = RegisterOp.COPY_BACK or test
                    row.right = (copy.destination shl 8) or copy.left
                    copy.omitted = true
                }
                continue
            }
        }
        if (superinstructions && row.opcode == ScalarOp.LOAD) {
            val pair = if (before < 0) null else composeLoads(rows[before], row, before + 1)
            if (pair == null) previous = index
            else {
                rows[before].omitted = true
                rows[index] = pair
            }
            continue
        }
        if (!row.canChain()) continue
        previous = index
        if (before < 0) continue
        val producer = rows[before]
        if (producer.scope !== row.scope || producer.opcode == ScalarOp.MOVE) continue
        val slot = producer.destination
        val name = before + 1
        val right = when {
            row.leftName == name && row.lastReads and 1 != 0 && row.left and 255 == slot -> false
            row.rightName == name && row.lastReads and 2 != 0 && row.right == slot -> true
            else -> continue
        }
        if (superinstructions) {
            val load = producer.opcode == ScalarOp.LOAD
            val pair = if (load) composeLoadNumeric(producer, row, right) else compose(producer, row, right)
            if (pair != null) {
                producer.omitted = true
                rows[index] = pair
                if (load) previous = -1
                continue
            }
            if (load) continue
        }
        if (accumulator) {
            producer.destination = RegisterOp.ACC
            if (!right) row.left = (row.left and 255.inv()) or RegisterOp.ACC
            // A wide unary operation names the same register twice.
            if (right || row.rightName == name && row.right == slot) row.right = RegisterOp.ACC
        }
    }
    if (superinstructions && mixed && usesMemory) joinLoadTrees()
    // Keep ordinary arithmetic free of accumulator tests in all four builds.
    if (accumulator) for (row in rows) {
        if (row.omitted || !row.canChain()) continue
        if (row.destination != RegisterOp.ACC && row.left and 255 != RegisterOp.ACC &&
            (row.operation and ScalarOp.IMMEDIATE != 0 || row.right != RegisterOp.ACC)
        ) continue
        if (row.opcode == ScalarOp.NUMERIC) row.operation = RegisterOp.ACC_WIDE
        else {
            row.left = (row.opcode shl 8) or row.left
            row.operation = RegisterOp.ACC_I32 or (row.operation and ScalarOp.IMMEDIATE)
        }
    }
}

/**
 * A full v128.load immediately followed by a pure vector operator provides its final
 * input. No other instruction, even an omitted copy or cost-only row, may intervene.
 * Its recovery map still describes the address and all earlier inputs to the operator.
 */
internal fun ScalarGraph.scheduleVectorLoads() {
    for (index in 1 until rows.size) {
        val consumer = rows[index]
        if (consumer.opcode != ScalarOp.SIMD || consumer.entry != null || consumer.omitted) continue
        val load = rows[index - 1]
        if (load.omitted || load.opcode != ScalarOp.SIMD_MEMORY || load.simd.operation.subOpcode != 0 ||
            load.destination < locals || load.scope !== consumer.scope || load.pc + 1 != consumer.pc ||
            load.after != consumer.offset || load.cost != 1 || consumer.cost != 1
        ) continue
        val op = consumer.simd.operation
        val inputs = op.inputs
        if (op.result !== ValType.V128 || inputs.isEmpty() || inputs.any { it !== ValType.V128 }) continue
        // SSA names are one-based. A source may be forwarded only once.
        val slot = load.destination
        val peers = when (inputs.size) {
            1 -> {
                if (consumer.leftName != index || consumer.left != slot) continue
                0
            }
            2 -> {
                if (consumer.rightName != index || consumer.right != slot ||
                    consumer.leftName == index || consumer.left == slot) continue
                consumer.left shl 8
            }
            3 -> {
                if (consumer.thirdName != index || consumer.third != slot ||
                    consumer.leftName == index || consumer.left == slot ||
                    consumer.rightName == index || consumer.right == slot) continue
                (consumer.left shl 8) or (consumer.right shl 16)
            }
            else -> continue
        }
        if (consumer.lastReads and (1 shl inputs.lastIndex) == 0) continue
        val handler = RegisterOp.LOAD_VECTOR or (op.subOpcode shl (RegisterOp.PAYLOAD_SHIFT + 8))
        val displacement = (load.simd as Instr.Simd.Memory).offset.toInt()
        rows[index] = load.withConsumer(consumer, handler, load.left or peers, displacement)
        load.omitted = true
    }
}

private fun ScalarRow.withConsumer(consumer: ScalarRow, op: Int, a: Int, b: Int): ScalarRow =
    ScalarRow(scope, pc, height, op, consumer.destination, a, b, null, consumer.after - offset).also {
        it.offset = offset
        it.recovery = recovery
    }

private val ScalarRow.arithmeticOpcode: Int get() = if (opcode == ScalarOp.NUMERIC) left ushr 8 else opcode

/** The intermediate has no physical slot. Only a unary operator can ignore a duplicate input. */
private fun ScalarRow.otherInput(producer: ScalarRow, reverse: Boolean): Int = when {
    reverse -> left and 255
    operation and ScalarOp.IMMEDIATE != 0 -> RegisterOp.LITERAL
    right != producer.destination -> right
    opcode == ScalarOp.NUMERIC && numericOperator(arithmeticOpcode)?.arity == 1 -> 0
    else -> -1
}

// On a wide chain, retain the last-use names of the two outer operands (z, w).
// The inner operands are already fixed when this chain is formed.
private fun ScalarRow.otherLastUse(reverse: Boolean): Int = when {
    reverse && lastReads and 1 != 0 -> leftName
    !reverse && lastReads and 2 != 0 -> rightName
    else -> 0
}

/** A pointer in a consumed stack slot has no observable write. Retry both reads on either fault. */
private fun ScalarGraph.composeLoads(first: ScalarRow, second: ScalarRow, name: Int): ScalarRow? {
    if (first.opcode != ScalarOp.LOAD || first.left and 255 != 0x28 || first.scope !== second.scope ||
        first.destination < locals || second.left ushr 8 != first.destination ||
        second.leftName != name || second.lastReads and 1 == 0 ||
        first.right !in 0..0xffff || second.right !in 0..0xffff
    ) return null
    return first.withConsumer(
        second, RegisterOp.PAIR_LOAD,
        (first.left and 255.inv()) or (second.left and 255), (first.right shl 16) or second.right,
    )
}

/** Fold the read into its pure consumer. A fault still observes the original address. */
private fun ScalarGraph.composeLoadNumeric(first: ScalarRow, second: ScalarRow, reverse: Boolean): ScalarRow? {
    if (first.destination < locals) return null
    val outer = second.arithmeticOpcode
    // LOAD_WIDE has only the bits above the handler and the destination byte.
    if (outer ushr (Int.SIZE_BITS - RegisterOp.PAYLOAD_SHIFT - 8) != 0) return null
    val other = second.otherInput(first, reverse)
    if (other < 0 || other == RegisterOp.LITERAL && first.right != 0) return null
    val opcode = if (second.opcode == ScalarOp.NUMERIC) RegisterOp.LOAD_WIDE else RegisterOp.LOAD_I32
    val operation = opcode or (if (reverse) RegisterOp.REVERSE else 0) or (outer shl (RegisterOp.PAYLOAD_SHIFT + 8))
    val extra = if (other == RegisterOp.LITERAL) second.right else first.right
    return first.withConsumer(second, operation, (other shl 24) or first.left, extra)
}

private fun ScalarRow.canChain(): Boolean {
    if (target != null || recovery != null) return false
    if (opcode == ScalarOp.NUMERIC) return true
    // Higher input bytes on an arithmetic row already contain a fused operation.
    return left ushr 8 == 0 && opcode.i32Arity() == 2
}

/**
 * Pack (x op y) op z or z op (x op y) without reassociating either operation.
 * The header contains the outer opcode above the result byte. The first input
 * contains three register bytes and the inner opcode. The last word can
 * hold one full-width literal or two independent signed 16-bit literals. Wide
 * operations take only registers, leaving that word free for one more use.
 */
private fun compose(first: ScalarRow, second: ScalarRow, reverse: Boolean): ScalarRow? {
    if (first.opcode == RegisterOp.CHAIN_WIDE) {
        if (first.right != 0 || second.opcode != ScalarOp.NUMERIC) return null
        val other = second.otherInput(first, reverse)
        if (other < 0) return null
        val last = (second.arithmeticOpcode shl 8) or other or (if (reverse) RegisterOp.REVERSE_LAST else 0)
        return first.withConsumer(second, first.operation, first.left, last).also {
            it.leftName = first.leftName
            it.rightName = second.otherLastUse(reverse)
        }
    }
    if (first.opcode == RegisterOp.PAIR_I32) return null
    val wide = first.opcode == ScalarOp.NUMERIC
    if (wide != (second.opcode == ScalarOp.NUMERIC)) return null
    val inner = first.arithmeticOpcode
    val outer = second.arithmeticOpcode
    if (inner > 255 || outer > 255) return null
    val immediateY = first.operation and ScalarOp.IMMEDIATE != 0
    val x = first.left and 255
    val y = if (immediateY) RegisterOp.LITERAL else first.right
    val z = second.otherInput(first, reverse)
    if (z < 0) return null
    val immediateZ = z == RegisterOp.LITERAL
    val literal = when {
        immediateY && immediateZ -> {
            if (first.right !in Short.MIN_VALUE..Short.MAX_VALUE || second.right !in Short.MIN_VALUE..Short.MAX_VALUE) return null
            (second.right shl 16) or (first.right and 0xffff)
        }
        immediateY -> first.right
        immediateZ -> second.right
        else -> 0
    }
    val opcode = if (wide) RegisterOp.CHAIN_WIDE else RegisterOp.PAIR_I32
    val flags = if (reverse) RegisterOp.REVERSE else 0
    val operation = opcode or flags or (outer shl (RegisterOp.PAYLOAD_SHIFT + 8))
    val inputs = x or (y shl 8) or (z shl 16) or (inner shl 24)
    return first.withConsumer(second, operation, inputs, literal).also {
        if (wide) it.leftName = second.otherLastUse(reverse)
    }
}

/**
 * A loaded value can be the second or third operation's other input while the
 * first operation computes an independent subexpression. Keep the load first,
 * with its original fault site. Only the final result needs a destination.
 */
private fun ScalarGraph.joinLoadTrees() {
    var previous = -1
    for (index in rows.indices) {
        val chain = rows[index]
        if (chain.entry != null) previous = -1
        if (chain.omitted) continue
        val before = previous
        previous = if (chain.opcode == RegisterOp.LOAD_WIDE) index else -1
        if (before < 0 || chain.opcode != RegisterOp.CHAIN_WIDE) continue
        val producer = rows[before]
        val slot = producer.destination
        if (producer.scope !== chain.scope || slot !in locals until RegisterOp.ACC || producer.right != 0) continue
        val loadedOp = producer.operation ushr (RegisterOp.PAYLOAD_SHIFT + 8)
        val third = (chain.right ushr 8) and 0xffff
        if (loadedOp > 255 || third > 255) continue
        val x = chain.left and 255
        val y = (chain.left ushr 8) and 255
        val z = (chain.left ushr 16) and 255
        val w = chain.right and 255
        if (x == slot || y == slot || (x or y or z or w) > 127) continue
        val other = when {
            chain.leftName == before + 1 && z == slot -> w
            chain.rightName == before + 1 && w == slot && third != 0 -> z or RegisterOp.TREE_LOAD_LAST
            else -> continue
        }
        val load = producer.left and 255
        val address = (producer.left ushr 8) and 255
        val peer = producer.left ushr 24
        val first = chain.left ushr 24
        val second = chain.operation ushr (RegisterOp.PAYLOAD_SHIFT + 8)
        val op = RegisterOp.LOAD_TREE or (producer.operation and RegisterOp.REVERSE) or ((load - 0x28) shl 18) or
            (if (chain.operation and RegisterOp.REVERSE != 0) RegisterOp.TREE_REVERSE_SECOND else 0) or
            (if (chain.right and RegisterOp.REVERSE_LAST != 0) RegisterOp.TREE_REVERSE_THIRD else 0) or (loadedOp shl 24)
        val alignment = checkNotNull(scalarAccess(load)).alignment
        val a = address or (peer shl 8) or (x shl 16) or (y shl 23) or (alignment shl 30)
        val b = other or (first shl 8) or (second shl 16) or (third shl 24)
        producer.omitted = true
        rows[index] = producer.withConsumer(chain, op, a, b)
    }
}

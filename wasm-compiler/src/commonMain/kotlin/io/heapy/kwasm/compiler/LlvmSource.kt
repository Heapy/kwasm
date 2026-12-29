package io.heapy.kwasm.compiler

import io.heapy.kwasm.ir.SsaInstruction
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.SsaValue

/**
 * Typed operations on opaque pointers. Each virtual register has a private stack slot.
 * LLVM promotes these slots to phis. No signed-overflow or no-alias promises are needed.
 */
internal fun NativeBody.llvm(symbol: String): String = buildString {
    var id = 0
    fun temp(expression: String): String {
        val ref = "%t${id++}"
        appendLine("  $ref = $expression")
        return ref
    }
    fun slot(i: Int) = temp("getelementptr i64, ptr %s, i64 $i")
    fun read(i: Int) = temp("load i32, ptr %v$i, align 4")
    fun read(value: SsaValue) = if (value.name == 0) value.literal.toInt().toString() else read(value.slot)
    fun write(i: Int, rhs: String) = appendLine("  store i32 $rhs, ptr %v$i, align 4")
    fun spill(i: Int, value: String) {
        val result = temp("sext i32 $value to i64")
        appendLine("  store i64 $result, ptr ${slot(i)}, align 8")
    }
    fun address(op: SsaInstruction): String {
        val base = temp("zext i32 ${read(op.inputs.first())} to i64")
        val offset = temp("add i64 $base, ${op.immediate}")
        return temp("getelementptr i8, ptr %m, i64 $offset")
    }
    fun numeric(op: SsaInstruction): String {
        val a = read(op.inputs[0])
        val b = read(op.inputs[1])
        if (op.opcode == 0x77 || op.opcode == 0x78) {
            val fn = if (op.opcode == 0x77) "fshl" else "fshr"
            return temp("call i32 @llvm.$fn.i32(i32 $a, i32 $a, i32 $b)")
        }
        val rhs = if (op.opcode in 0x74..0x76) temp("and i32 $b, 31") else b
        val operation = when (op.opcode) {
            0x6a -> "add"
            0x6b -> "sub"
            0x6c -> "mul"
            0x71 -> "and"
            0x72 -> "or"
            0x73 -> "xor"
            0x74 -> "shl"
            0x75 -> "ashr"
            0x76 -> "lshr"
            else -> error("unsupported numeric operation")
        }
        return temp("$operation i32 $a, $rhs")
    }

    appendLine("declare i32 @llvm.fshl.i32(i32, i32, i32)")
    appendLine("declare i32 @llvm.fshr.i32(i32, i32, i32)")
    appendLine("define i32 @$symbol(ptr %s, ptr %m, i32 %limit, ptr %stop) {")
    appendLine("entry:")
    for (i in 0 until slots) appendLine("  %v$i = alloca i32, align 4")
    for (i in 0 until locals) {
        val full = temp("load i64, ptr ${slot(i)}, align 8")
        write(i, temp("trunc i64 $full to i32"))
    }
    appendLine("  br label %body")
    appendLine("body:")
    appendLine("  %n = phi i32 [ 0, %entry ], [ %done, %poll ]")
    for (op in operations) {
        val width = op.accessWidth * 8
        val rhs = when (op.op) {
            SsaOp.Copy -> read(op.inputs.first())
            SsaOp.Constant -> op.immediate.toInt().toString()
            SsaOp.Numeric -> numeric(op)
            SsaOp.Load -> {
                val bits = temp("load i$width, ptr ${address(op)}, align 1")
                val extend = if (op.opcode == 0x2c || op.opcode == 0x2e) "sext" else "zext"
                if (width == 32) bits else temp("$extend i$width $bits to i32")
            }
            SsaOp.Store -> {
                val value = read(op.inputs[1])
                val bits = if (width == 32) value else temp("trunc i32 $value to i$width")
                appendLine("  store i$width $bits, ptr ${address(op)}, align 1")
                continue
            }
            else -> error("unsupported native operation")
        }
        write(op.outputs.single().slot, rhs)
    }
    appendLine("  %done = add i32 %n, 1")
    appendLine("  %more = icmp ult i32 %done, %limit")
    appendLine("  br i1 %more, label %poll, label %exit")
    appendLine("poll:")
    appendLine("  %signal = load atomic i8, ptr %stop acquire, align 1")
    appendLine("  %ready = icmp eq i8 %signal, 0")
    appendLine("  br i1 %ready, label %body, label %exit")
    appendLine("exit:")
    for (i in 0 until locals) spill(i, read(i))
    for ((i, value) in checkNotNull(branch.recovery).withIndex()) spill(locals + i, read(value))
    appendLine("  ret i32 %done")
    appendLine("}")
}

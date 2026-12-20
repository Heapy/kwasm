package io.heapy.kwasm.binary

import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.binary.SimdSignature.*
import io.heapy.kwasm.binary.ValType.*

/** The address operand is supplied by the selected memory (i32 or i64). */
internal enum class SimdSignature(val result: ValType?, vararg operands: ValType) {
    VALUE(V128),
    V_TO_VOID(null, V128),
    BINARY(V128, V128, V128),
    I32_TO_V(V128, I32),
    I64_TO_V(V128, I64),
    F32_TO_V(V128, F32),
    F64_TO_V(V128, F64),
    V_TO_I32(I32, V128),
    V_I32_TO_V(V128, V128, I32),
    V_TO_I64(I64, V128),
    V_I64_TO_V(V128, V128, I64),
    V_TO_F32(F32, V128),
    V_F32_TO_V(V128, V128, F32),
    V_TO_F64(F64, V128),
    V_F64_TO_V(V128, V128, F64),
    UNARY(V128, V128),
    TERNARY(V128, V128, V128, V128),
    ;

    val inputs = operands.asList().frozen()
}

@InternalKwasmApi
public enum class SimdImmediate { NONE, CONSTANT, SHUFFLE, LANE, MEMORY, MEMORY_LANE }

/** One descriptor per assigned Core 3.0 vector opcode. Shared with the WAT writer. */
@InternalKwasmApi
public class SimdOperator internal constructor(
    public val subOpcode: Int,
    public val mnemonic: String,
    signature: SimdSignature,
    public val memoryBytes: Int,
    public val laneCount: Int,
) {
    public val immediate: SimdImmediate = when {
        subOpcode == 0x0c -> SimdImmediate.CONSTANT
        subOpcode == 0x0d -> SimdImmediate.SHUFFLE
        memoryBytes != 0 -> if (laneCount == 0) SimdImmediate.MEMORY else SimdImmediate.MEMORY_LANE
        laneCount != 0 -> SimdImmediate.LANE
        else -> SimdImmediate.NONE
    }
    public val alignment: Int get() = if (memoryBytes == 0) 0 else memoryBytes.countTrailingZeroBits()
    public val inputs: List<ValType> = signature.inputs
    public val result: ValType? = signature.result
    internal val mayTrap: Boolean get() = memoryBytes != 0
    internal val plain = if (immediate == SimdImmediate.NONE) Instr.Simd.Plain(this) else null

    override fun toString(): String = mnemonic

    public companion object {
        public fun fromCode(subOpcode: Int): SimdOperator? = table.getOrNull(subOpcode)
        public val entries: List<SimdOperator> by lazy { table.filterNotNull().frozen() }
    }
}

private val table = arrayOfNulls<SimdOperator>(0x114).apply {
    fun op(code: Int, name: String, signature: SimdSignature, bytes: Int = 0, lanes: Int = 0) {
        this[code] = SimdOperator(code, name, signature, bytes, lanes)
    }

    op(0x00, "v128.load", VALUE, bytes = 16)
    op(0x01, "v128.load8x8_s", VALUE, bytes = 8)
    op(0x02, "v128.load8x8_u", VALUE, bytes = 8)
    op(0x03, "v128.load16x4_s", VALUE, bytes = 8)
    op(0x04, "v128.load16x4_u", VALUE, bytes = 8)
    op(0x05, "v128.load32x2_s", VALUE, bytes = 8)
    op(0x06, "v128.load32x2_u", VALUE, bytes = 8)
    op(0x07, "v128.load8_splat", VALUE, bytes = 1)
    op(0x08, "v128.load16_splat", VALUE, bytes = 2)
    op(0x09, "v128.load32_splat", VALUE, bytes = 4)
    op(0x0a, "v128.load64_splat", VALUE, bytes = 8)
    op(0x0b, "v128.store", V_TO_VOID, bytes = 16)
    op(0x0c, "v128.const", VALUE)
    op(0x0d, "i8x16.shuffle", BINARY)
    op(0x0e, "i8x16.swizzle", BINARY)
    op(0x0f, "i8x16.splat", I32_TO_V)
    op(0x10, "i16x8.splat", I32_TO_V)
    op(0x11, "i32x4.splat", I32_TO_V)
    op(0x12, "i64x2.splat", I64_TO_V)
    op(0x13, "f32x4.splat", F32_TO_V)
    op(0x14, "f64x2.splat", F64_TO_V)
    op(0x15, "i8x16.extract_lane_s", V_TO_I32, lanes = 16)
    op(0x16, "i8x16.extract_lane_u", V_TO_I32, lanes = 16)
    op(0x17, "i8x16.replace_lane", V_I32_TO_V, lanes = 16)
    op(0x18, "i16x8.extract_lane_s", V_TO_I32, lanes = 8)
    op(0x19, "i16x8.extract_lane_u", V_TO_I32, lanes = 8)
    op(0x1a, "i16x8.replace_lane", V_I32_TO_V, lanes = 8)
    op(0x1b, "i32x4.extract_lane", V_TO_I32, lanes = 4)
    op(0x1c, "i32x4.replace_lane", V_I32_TO_V, lanes = 4)
    op(0x1d, "i64x2.extract_lane", V_TO_I64, lanes = 2)
    op(0x1e, "i64x2.replace_lane", V_I64_TO_V, lanes = 2)
    op(0x1f, "f32x4.extract_lane", V_TO_F32, lanes = 4)
    op(0x20, "f32x4.replace_lane", V_F32_TO_V, lanes = 4)
    op(0x21, "f64x2.extract_lane", V_TO_F64, lanes = 2)
    op(0x22, "f64x2.replace_lane", V_F64_TO_V, lanes = 2)
    op(0x23, "i8x16.eq", BINARY)
    op(0x24, "i8x16.ne", BINARY)
    op(0x25, "i8x16.lt_s", BINARY)
    op(0x26, "i8x16.lt_u", BINARY)
    op(0x27, "i8x16.gt_s", BINARY)
    op(0x28, "i8x16.gt_u", BINARY)
    op(0x29, "i8x16.le_s", BINARY)
    op(0x2a, "i8x16.le_u", BINARY)
    op(0x2b, "i8x16.ge_s", BINARY)
    op(0x2c, "i8x16.ge_u", BINARY)
    op(0x2d, "i16x8.eq", BINARY)
    op(0x2e, "i16x8.ne", BINARY)
    op(0x2f, "i16x8.lt_s", BINARY)
    op(0x30, "i16x8.lt_u", BINARY)
    op(0x31, "i16x8.gt_s", BINARY)
    op(0x32, "i16x8.gt_u", BINARY)
    op(0x33, "i16x8.le_s", BINARY)
    op(0x34, "i16x8.le_u", BINARY)
    op(0x35, "i16x8.ge_s", BINARY)
    op(0x36, "i16x8.ge_u", BINARY)
    op(0x37, "i32x4.eq", BINARY)
    op(0x38, "i32x4.ne", BINARY)
    op(0x39, "i32x4.lt_s", BINARY)
    op(0x3a, "i32x4.lt_u", BINARY)
    op(0x3b, "i32x4.gt_s", BINARY)
    op(0x3c, "i32x4.gt_u", BINARY)
    op(0x3d, "i32x4.le_s", BINARY)
    op(0x3e, "i32x4.le_u", BINARY)
    op(0x3f, "i32x4.ge_s", BINARY)
    op(0x40, "i32x4.ge_u", BINARY)
    op(0x41, "f32x4.eq", BINARY)
    op(0x42, "f32x4.ne", BINARY)
    op(0x43, "f32x4.lt", BINARY)
    op(0x44, "f32x4.gt", BINARY)
    op(0x45, "f32x4.le", BINARY)
    op(0x46, "f32x4.ge", BINARY)
    op(0x47, "f64x2.eq", BINARY)
    op(0x48, "f64x2.ne", BINARY)
    op(0x49, "f64x2.lt", BINARY)
    op(0x4a, "f64x2.gt", BINARY)
    op(0x4b, "f64x2.le", BINARY)
    op(0x4c, "f64x2.ge", BINARY)
    op(0x4d, "v128.not", UNARY)
    op(0x4e, "v128.and", BINARY)
    op(0x4f, "v128.andnot", BINARY)
    op(0x50, "v128.or", BINARY)
    op(0x51, "v128.xor", BINARY)
    op(0x52, "v128.bitselect", TERNARY)
    op(0x53, "v128.any_true", V_TO_I32)
    op(0x54, "v128.load8_lane", UNARY, bytes = 1, lanes = 16)
    op(0x55, "v128.load16_lane", UNARY, bytes = 2, lanes = 8)
    op(0x56, "v128.load32_lane", UNARY, bytes = 4, lanes = 4)
    op(0x57, "v128.load64_lane", UNARY, bytes = 8, lanes = 2)
    op(0x58, "v128.store8_lane", V_TO_VOID, bytes = 1, lanes = 16)
    op(0x59, "v128.store16_lane", V_TO_VOID, bytes = 2, lanes = 8)
    op(0x5a, "v128.store32_lane", V_TO_VOID, bytes = 4, lanes = 4)
    op(0x5b, "v128.store64_lane", V_TO_VOID, bytes = 8, lanes = 2)
    op(0x5c, "v128.load32_zero", VALUE, bytes = 4)
    op(0x5d, "v128.load64_zero", VALUE, bytes = 8)
    op(0x5e, "f32x4.demote_f64x2_zero", UNARY)
    op(0x5f, "f64x2.promote_low_f32x4", UNARY)
    op(0x60, "i8x16.abs", UNARY)
    op(0x61, "i8x16.neg", UNARY)
    op(0x62, "i8x16.popcnt", UNARY)
    op(0x63, "i8x16.all_true", V_TO_I32)
    op(0x64, "i8x16.bitmask", V_TO_I32)
    op(0x65, "i8x16.narrow_i16x8_s", BINARY)
    op(0x66, "i8x16.narrow_i16x8_u", BINARY)
    op(0x67, "f32x4.ceil", UNARY)
    op(0x68, "f32x4.floor", UNARY)
    op(0x69, "f32x4.trunc", UNARY)
    op(0x6a, "f32x4.nearest", UNARY)
    op(0x6b, "i8x16.shl", V_I32_TO_V)
    op(0x6c, "i8x16.shr_s", V_I32_TO_V)
    op(0x6d, "i8x16.shr_u", V_I32_TO_V)
    op(0x6e, "i8x16.add", BINARY)
    op(0x6f, "i8x16.add_sat_s", BINARY)
    op(0x70, "i8x16.add_sat_u", BINARY)
    op(0x71, "i8x16.sub", BINARY)
    op(0x72, "i8x16.sub_sat_s", BINARY)
    op(0x73, "i8x16.sub_sat_u", BINARY)
    op(0x74, "f64x2.ceil", UNARY)
    op(0x75, "f64x2.floor", UNARY)
    op(0x76, "i8x16.min_s", BINARY)
    op(0x77, "i8x16.min_u", BINARY)
    op(0x78, "i8x16.max_s", BINARY)
    op(0x79, "i8x16.max_u", BINARY)
    op(0x7a, "f64x2.trunc", UNARY)
    op(0x7b, "i8x16.avgr_u", BINARY)
    op(0x7c, "i16x8.extadd_pairwise_i8x16_s", UNARY)
    op(0x7d, "i16x8.extadd_pairwise_i8x16_u", UNARY)
    op(0x7e, "i32x4.extadd_pairwise_i16x8_s", UNARY)
    op(0x7f, "i32x4.extadd_pairwise_i16x8_u", UNARY)
    op(0x80, "i16x8.abs", UNARY)
    op(0x81, "i16x8.neg", UNARY)
    op(0x82, "i16x8.q15mulr_sat_s", BINARY)
    op(0x83, "i16x8.all_true", V_TO_I32)
    op(0x84, "i16x8.bitmask", V_TO_I32)
    op(0x85, "i16x8.narrow_i32x4_s", BINARY)
    op(0x86, "i16x8.narrow_i32x4_u", BINARY)
    op(0x87, "i16x8.extend_low_i8x16_s", UNARY)
    op(0x88, "i16x8.extend_high_i8x16_s", UNARY)
    op(0x89, "i16x8.extend_low_i8x16_u", UNARY)
    op(0x8a, "i16x8.extend_high_i8x16_u", UNARY)
    op(0x8b, "i16x8.shl", V_I32_TO_V)
    op(0x8c, "i16x8.shr_s", V_I32_TO_V)
    op(0x8d, "i16x8.shr_u", V_I32_TO_V)
    op(0x8e, "i16x8.add", BINARY)
    op(0x8f, "i16x8.add_sat_s", BINARY)
    op(0x90, "i16x8.add_sat_u", BINARY)
    op(0x91, "i16x8.sub", BINARY)
    op(0x92, "i16x8.sub_sat_s", BINARY)
    op(0x93, "i16x8.sub_sat_u", BINARY)
    op(0x94, "f64x2.nearest", UNARY)
    op(0x95, "i16x8.mul", BINARY)
    op(0x96, "i16x8.min_s", BINARY)
    op(0x97, "i16x8.min_u", BINARY)
    op(0x98, "i16x8.max_s", BINARY)
    op(0x99, "i16x8.max_u", BINARY)
    op(0x9b, "i16x8.avgr_u", BINARY)
    op(0x9c, "i16x8.extmul_low_i8x16_s", BINARY)
    op(0x9d, "i16x8.extmul_high_i8x16_s", BINARY)
    op(0x9e, "i16x8.extmul_low_i8x16_u", BINARY)
    op(0x9f, "i16x8.extmul_high_i8x16_u", BINARY)
    op(0xa0, "i32x4.abs", UNARY)
    op(0xa1, "i32x4.neg", UNARY)
    op(0xa3, "i32x4.all_true", V_TO_I32)
    op(0xa4, "i32x4.bitmask", V_TO_I32)
    op(0xa7, "i32x4.extend_low_i16x8_s", UNARY)
    op(0xa8, "i32x4.extend_high_i16x8_s", UNARY)
    op(0xa9, "i32x4.extend_low_i16x8_u", UNARY)
    op(0xaa, "i32x4.extend_high_i16x8_u", UNARY)
    op(0xab, "i32x4.shl", V_I32_TO_V)
    op(0xac, "i32x4.shr_s", V_I32_TO_V)
    op(0xad, "i32x4.shr_u", V_I32_TO_V)
    op(0xae, "i32x4.add", BINARY)
    op(0xb1, "i32x4.sub", BINARY)
    op(0xb5, "i32x4.mul", BINARY)
    op(0xb6, "i32x4.min_s", BINARY)
    op(0xb7, "i32x4.min_u", BINARY)
    op(0xb8, "i32x4.max_s", BINARY)
    op(0xb9, "i32x4.max_u", BINARY)
    op(0xba, "i32x4.dot_i16x8_s", BINARY)
    op(0xbc, "i32x4.extmul_low_i16x8_s", BINARY)
    op(0xbd, "i32x4.extmul_high_i16x8_s", BINARY)
    op(0xbe, "i32x4.extmul_low_i16x8_u", BINARY)
    op(0xbf, "i32x4.extmul_high_i16x8_u", BINARY)
    op(0xc0, "i64x2.abs", UNARY)
    op(0xc1, "i64x2.neg", UNARY)
    op(0xc3, "i64x2.all_true", V_TO_I32)
    op(0xc4, "i64x2.bitmask", V_TO_I32)
    op(0xc7, "i64x2.extend_low_i32x4_s", UNARY)
    op(0xc8, "i64x2.extend_high_i32x4_s", UNARY)
    op(0xc9, "i64x2.extend_low_i32x4_u", UNARY)
    op(0xca, "i64x2.extend_high_i32x4_u", UNARY)
    op(0xcb, "i64x2.shl", V_I32_TO_V)
    op(0xcc, "i64x2.shr_s", V_I32_TO_V)
    op(0xcd, "i64x2.shr_u", V_I32_TO_V)
    op(0xce, "i64x2.add", BINARY)
    op(0xd1, "i64x2.sub", BINARY)
    op(0xd5, "i64x2.mul", BINARY)
    op(0xd6, "i64x2.eq", BINARY)
    op(0xd7, "i64x2.ne", BINARY)
    op(0xd8, "i64x2.lt_s", BINARY)
    op(0xd9, "i64x2.gt_s", BINARY)
    op(0xda, "i64x2.le_s", BINARY)
    op(0xdb, "i64x2.ge_s", BINARY)
    op(0xdc, "i64x2.extmul_low_i32x4_s", BINARY)
    op(0xdd, "i64x2.extmul_high_i32x4_s", BINARY)
    op(0xde, "i64x2.extmul_low_i32x4_u", BINARY)
    op(0xdf, "i64x2.extmul_high_i32x4_u", BINARY)
    op(0xe0, "f32x4.abs", UNARY)
    op(0xe1, "f32x4.neg", UNARY)
    op(0xe3, "f32x4.sqrt", UNARY)
    op(0xe4, "f32x4.add", BINARY)
    op(0xe5, "f32x4.sub", BINARY)
    op(0xe6, "f32x4.mul", BINARY)
    op(0xe7, "f32x4.div", BINARY)
    op(0xe8, "f32x4.min", BINARY)
    op(0xe9, "f32x4.max", BINARY)
    op(0xea, "f32x4.pmin", BINARY)
    op(0xeb, "f32x4.pmax", BINARY)
    op(0xec, "f64x2.abs", UNARY)
    op(0xed, "f64x2.neg", UNARY)
    op(0xef, "f64x2.sqrt", UNARY)
    op(0xf0, "f64x2.add", BINARY)
    op(0xf1, "f64x2.sub", BINARY)
    op(0xf2, "f64x2.mul", BINARY)
    op(0xf3, "f64x2.div", BINARY)
    op(0xf4, "f64x2.min", BINARY)
    op(0xf5, "f64x2.max", BINARY)
    op(0xf6, "f64x2.pmin", BINARY)
    op(0xf7, "f64x2.pmax", BINARY)
    op(0xf8, "i32x4.trunc_sat_f32x4_s", UNARY)
    op(0xf9, "i32x4.trunc_sat_f32x4_u", UNARY)
    op(0xfa, "f32x4.convert_i32x4_s", UNARY)
    op(0xfb, "f32x4.convert_i32x4_u", UNARY)
    op(0xfc, "i32x4.trunc_sat_f64x2_s_zero", UNARY)
    op(0xfd, "i32x4.trunc_sat_f64x2_u_zero", UNARY)
    op(0xfe, "f64x2.convert_low_i32x4_s", UNARY)
    op(0xff, "f64x2.convert_low_i32x4_u", UNARY)
    op(0x100, "i8x16.relaxed_swizzle", BINARY)
    op(0x101, "i32x4.relaxed_trunc_f32x4_s", UNARY)
    op(0x102, "i32x4.relaxed_trunc_f32x4_u", UNARY)
    op(0x103, "i32x4.relaxed_trunc_f64x2_s_zero", UNARY)
    op(0x104, "i32x4.relaxed_trunc_f64x2_u_zero", UNARY)
    op(0x105, "f32x4.relaxed_madd", TERNARY)
    op(0x106, "f32x4.relaxed_nmadd", TERNARY)
    op(0x107, "f64x2.relaxed_madd", TERNARY)
    op(0x108, "f64x2.relaxed_nmadd", TERNARY)
    op(0x109, "i8x16.relaxed_laneselect", TERNARY)
    op(0x10a, "i16x8.relaxed_laneselect", TERNARY)
    op(0x10b, "i32x4.relaxed_laneselect", TERNARY)
    op(0x10c, "i64x2.relaxed_laneselect", TERNARY)
    op(0x10d, "f32x4.relaxed_min", BINARY)
    op(0x10e, "f32x4.relaxed_max", BINARY)
    op(0x10f, "f64x2.relaxed_min", BINARY)
    op(0x110, "f64x2.relaxed_max", BINARY)
    op(0x111, "i16x8.relaxed_q15mulr_s", BINARY)
    op(0x112, "i16x8.relaxed_dot_i8x16_i7x16_s", BINARY)
    op(0x113, "i32x4.relaxed_dot_i8x16_i7x16_add_s", TERNARY)
}

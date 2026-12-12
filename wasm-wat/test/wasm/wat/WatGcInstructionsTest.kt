package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class WatGcInstructionsTest {
    // Section bytes from wasm-tools parse 1.264.0, checked with wasm-tools validate.
    private fun assertBinary(body: String, sections: String) {
        assertContentEquals(("0061736d01000000" + sections).hexToByteArray(), WatComposer.compose("(module $body)"))
    }

    @Test
    fun gcInstructionsEncodeTypeIndicesSegmentsNullabilityAndBranchFlags() {
        assertBinary(
            "(type (struct (field (mut i8)))) (func (result i32) i32.const 255 struct.new 0 struct.get_s 0 0)",
            "0109025f0178016000017f030201010a0e010c0041ff01fb0000fb0300000b",
        )
        assertBinary(
            "(type (array (mut i16))) (data \"abcd\") (func (result i32) i32.const 0 i32.const 2 array.new_data 0 0 i32.const 1 array.get_u 0)",
            "0108025e77016000017f030201010c01010a11010f0041004102fb0900004101fb0d000b0b0701010461626364",
        )
        assertBinary(
            "(type (array funcref)) (elem func) (func (result i32) (array.len (array.new_elem 0 0 (i32.const 0) (i32.const 0))))",
            "0108025e70006000017f030201010904010100000a0e010c0041004100fb0a0000fb0f0b",
        )
        assertBinary(
            "(func (param anyref) (result i32) local.get 0 ref.test (ref null i31))",
            "01060160016e017f030201000a090107002000fb156c0b",
        )
        assertBinary(
            "(func (param anyref) (result i32) (i31.get_u (ref.cast (ref i31) (local.get 0))))",
            "01060160016e017f030201000a0b0109002000fb166cfb1e0b",
        )
        assertBinary(
            "(func (param anyref) (result i31ref) block (result i31ref) local.get 0 br_on_cast 0 anyref i31ref drop ref.null i31 end)",
            "01060160016e016c030201000a12011000026c2000fb1803006e6c1ad06c0b0b",
        )
        assertBinary(
            "(func (param anyref) (result anyref) block (result anyref) local.get 0 br_on_cast_fail 0 anyref (ref i31) end)",
            "01060160016e016e030201000a0f010d00026e2000fb1901006e6c0b0b",
        )
        assertBinary(
            "(func (result i32) i32.const -1 ref.i31 extern.convert_any any.convert_extern ref.cast (ref i31) i31.get_s)",
            "0105016000017f030201000a11010f00417ffb1cfb1bfb1afb166cfb1d0b",
        )
        assertBinary(
            "(type (array i32)) (func (result i32) i32.const 9 i32.const 10 array.new_fixed 0 2 array.len)",
            "0108025e7f006000017f030201010a0e010c004109410afb080002fb0f0b",
        )
    }

    @Test
    fun fieldNamesAreScopedToTheirDeclaringTypeAndCountUnnamedFields() {
        val declarations =
            "(type \$a (struct (field \$x i32))) (type \$b (struct (field i64 f32) (field \$x (mut i32))))"
        assertContentEquals(
            WatComposer.compose(
                "(module $declarations (func struct.new_default 0 struct.get 0 0 drop " +
                    "struct.new_default 1 i32.const 5 struct.set 1 2))",
            ),
            WatComposer.compose(
                "(module $declarations (func (drop (struct.get \$a \$x (struct.new_default \$a))) " +
                    "(struct.set \$b \$x (struct.new_default \$b) (i32.const 5))))",
            ),
        )
    }

    @Test
    fun rejectsMissingIndicesUnknownNamesAndNumericCastTypes() {
        for (body in listOf(
            "(type (struct)) (func struct.get 0 \$undefined)",
            "(type (struct (field \$x i32) (field \$x i64)))",
            "(func array.copy 0)",
            "(func array.new_fixed 0 \$count)",
            "(func array.init_data 0 \$missing)",
            "(func array.new_elem 0 \$missing)",
            "(func ref.test i32)",
            "(func ref.cast)",
            "(func (ref.cast (i32.const 1)))",
            "(func br_on_cast 0 anyref)",
            "(func (br_on_cast_fail \$missing anyref (ref i31)))",
        )) {
            assertFailsWith<WatException>(body) { WatComposer.compose("(module $body)") }
        }
    }
}

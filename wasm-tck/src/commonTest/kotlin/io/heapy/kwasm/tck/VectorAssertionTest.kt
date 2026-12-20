package io.heapy.kwasm.tck

import io.heapy.kwasm.Value
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VectorAssertionTest {
    private fun vector(type: String, vararg lanes: String) = WastValue("v128", laneType = type, lanes = lanes.toList())

    @Test
    fun floatClassesApplyToIndividualLanesAndNumericLanesCompareByBits() {
        val expected = vector("f32", "nan:canonical", "nan:arithmetic", "0", "0x80000000")
        fun actual(a: String, b: String, c: String) = vector("i32", a, b, c, "0x80000000").toRuntimeValue()
        assertTrue(expected.matches(actual("0xffc00000", "0x7fc00001", "0")))
        assertFalse(expected.matches(actual("0xffc00001", "0x7fc00001", "0")))
        assertFalse(expected.matches(actual("0xffc00000", "0x7f800001", "0")))
        assertFalse(expected.matches(actual("0xffc00000", "0x7fc00001", "0x80000000")))
        val double = vector("f64", "nan:arithmetic", "nan:canonical")
        assertTrue(double.matches(vector("i64", "0xfff8000000000001", "0x7ff8000000000000").toRuntimeValue()))
        assertFalse(double.matches(vector("i64", "0xfff8000000000001", "0x7ff8000000000001").toRuntimeValue()))
    }

    @Test
    fun eitherIsAnAlternativeBetweenCompleteResults() {
        fun parse(choice: String) = WastScript.parse(
            """{"source_filename":"choice.wast","commands":[{"type":"assert_return",
                "action":{"type":"invoke","field":"f","args":[]},$choice}]}""",
        ).commands.single() as WastCommand.AssertReturn

        val values = """[{"type":"v128","lane_type":"i64","value":["1","2"]},
                         {"type":"v128","lane_type":"i64","value":["3","4"]}]"""
        val command = parse(""""either":$values""")
        assertEquals(2, command.either.size)
        fun result(a: String, b: String) = vector("i64", a, b).toRuntimeValue()
        assertTrue(command.matchesAlternative(listOf(result("1", "2"))))
        assertTrue(command.matchesAlternative(listOf(result("3", "4"))))
        assertFalse(command.matchesAlternative(listOf(result("1", "4"))))
        assertFalse(command.matchesAlternative(listOf(result("1", "2"), Value.I32(0))))
        assertFalse(command.matchesAlternative(emptyList()))
        assertFailsWith<WastManifestException> { parse(""""either":[]""") }
        assertFailsWith<WastManifestException> { parse(""""expected":[],"either":$values""") }
    }
}

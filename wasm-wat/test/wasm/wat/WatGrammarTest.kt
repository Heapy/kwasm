package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class WatGrammarTest {
    @Test
    fun annotationsDisappearBetweenTokensAndBalanceStringsCommentsAndNestedLists() {
        val valid = """
            ((@section) module (@"metadata" , ; [ { } ] "()" (; ) ;) (@nested @ () (@)))
              ((@note) func (@x ;; )
              )))
        """.trimIndent()
        assertContentEquals(WatComposer.compose("(module (func))"), WatComposer.compose(valid))
        for (invalid in listOf(
            "(@)", "(@ )", "(@\"\")", "(@\"\\ff\")", "(@tag \"unterminated)",
            "(@tag (unbalanced)", "(@tag \u0000)", "(@tag é)", "(@tag (; open)",
        )) {
            assertFailsWith<WatException>(invalid) { WatComposer.compose(invalid) }
        }
    }

    @Test
    fun deepListsAndFoldedInstructionsDoNotUseTheHostStack() {
        val depth = 12_000
        val open = "(i32.eqz ".repeat(depth)
        val close = ")".repeat(depth)
        val folded = "(func (result i32) $open(i32.const 0)$close)"
        val flat = "(func (result i32) i32.const 0 " + "i32.eqz ".repeat(depth) + ")"
        assertContentEquals(WatComposer.compose(flat), WatComposer.compose(folded))
        val blocks = "(func " + "(block ".repeat(depth) + "(nop)$close)"
        val unfolded = "(func " + "block ".repeat(depth) + "nop " + "end ".repeat(depth) + ")"
        assertContentEquals(WatComposer.compose(unfolded), WatComposer.compose(blocks))
        assertFailsWith<WatException> { WatComposer.compose(open) }
    }

    @Test
    fun eachNewlineTerminatesLineCommentsIncludingInsideAnnotations() {
        for (newline in listOf("\r", "\n", "\r\n")) {
            assertContentEquals(
                WatComposer.compose("(func)"),
                WatComposer.compose(";; comment${newline}(@a ;; inner${newline})(func)"),
            )
        }
    }

    @Test
    fun escapesRequireAsciiHexAndCharactersMustBeUnicodeScalars() {
        for (invalid in listOf(
            "(data \"\\１0\")", "(data \"\\0١\")", "(data \"\\u{０}\")",
            "(data \"\uD800\")", "(data \"\uDC00\")", ";; \uDFFF", "(; \uD800 ;)",
        )) {
            assertFailsWith<WatException> { WatComposer.compose(invalid) }
        }
        assertContentEquals(
            WatComposer.compose("(data \"\\u{1_f680}\")"),
            WatComposer.compose(";; 🚀\r(; 🚀 ;)(data \"🚀\")"),
        )
    }

    @Test
    fun stringsAndQuotedIdentifiersNeedSeparatorsButCommentsAndParenthesesDelimitTokens() {
        for (invalid in listOf(
            "(data\"x\")", "(data \"x\"\"y\")", "(data \$a\"x\")", "(func $\"x\"0)",
            "(func $\"x\"\$y)", "(global anyfunc (ref.null func))",
        )) {
            assertFailsWith<WatException>(invalid) { WatComposer.compose(invalid) }
        }
        assertContentEquals(
            WatComposer.compose("""(data "a" "b")"""),
            WatComposer.compose("""(data(;;)"a"(; separator ;)"b")"""),
        )
        assertContentEquals(
            WatComposer.compose("(func \$f (nop))"),
            WatComposer.compose("""(func $"f"(nop))"""),
        )
    }

    @Test
    fun parametersPrecedeResultsAndInstructionTypeUsesCannotIntroduceBindings() {
        for (invalid in listOf(
            "(type (func (result \$x i32)))",
            "(func (result i32) (param i32) local.get 0)",
            "(func (param i32) (type 0))",
            "(func (type 0) (type 0))",
            "(func block (param \$x i32) end)",
            "(func (loop (result i32) (param i32)))",
            "(func (if i32.const 0 (then)))",
            "(func (call_indirect (param \$x i32) (i32.const 0)))",
            "(func return_call_indirect (result i32) (type 0))",
        )) {
            assertFailsWith<WatException>(invalid) { WatComposer.compose(invalid) }
        }
        assertContentEquals(
            WatComposer.compose("(func (param i32) (result i32) local.get 0)"),
            WatComposer.compose("(func (param \$x i32) (result i32) local.get \$x)"),
        )
    }
}

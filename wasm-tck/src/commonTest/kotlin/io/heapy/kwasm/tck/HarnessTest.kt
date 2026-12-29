package io.heapy.kwasm.tck

import io.heapy.kwasm.ArrayObject
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StructObject
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.LimitExceeded
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.wat.WatComposer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class HarnessTest {
    @Test
    fun compilerDecodesOnlyValidAssetsInTheRunnersProfileAndThreadOrder() {
        val script = WastScript("nested.wast", listOf(
            WastCommand.ModuleDefinition(1, "definition", null),
            WastCommand.Thread(2, null, null, listOf(
                WastCommand.AssertInvalid(3, "invalid", "type mismatch"),
                WastCommand.Thread(4, null, null, listOf(WastCommand.Module(5, "quoted", moduleType = "text"))),
                WastCommand.AssertUnlinkable(6, "missing", "unknown import"),
            )),
            WastCommand.AssertUninstantiable(7, "trap", "unreachable"),
        ))
        val loads = mutableListOf<String>()
        val assets = TckAssetLoader { filename ->
            loads += filename
            when (filename) {
                "quoted" -> "(module (memory 7 (pagesize 1)))".encodeToByteArray()
                "definition", "missing", "trap" -> WatComposer.compose("(module)")
                else -> error("Read a negative test asset")
            }
        }
        val modules = script.compilerInputs(corpusFeatures("custom-page-sizes"), assets).toList()
        assertEquals(listOf("definition", "quoted", "missing", "trap"), loads)
        assertEquals(1uL, modules[1].memories.single().type.pageSize)
        assertFailsWith<UnsupportedFeature> { script.compilerInputs(corpusFeatures(null), assets).toList() }
    }

    @Test
    fun aQuotedModuleUsesTheTextParserUnlessTheConverterSuppliesABinary(): Unit = runBlocking {
        val script = WastScript.parse("""
            {"source_filename":"quoted.wast","commands":[
              {"type":"module","line":1,"filename":"first.wat","module_type":"text"},
              {"type":"module","line":2,"filename":"unused.wat","binary_filename":"second.wasm","module_type":"text"},
              {"type":"module","line":3,"filename":"invalid.wat","module_type":"text"}
            ]}
        """)
        val assets = mapOf(
            "first.wat" to "(func)".encodeToByteArray(),
            "second.wasm" to WatComposer.compose("(module)"),
            "invalid.wat" to "(func unreachable".encodeToByteArray(),
        )
        val report = WastRunner(TckAssetLoader { assets.getValue(it) }).run(script)
        assertEquals(2, report.passed, report.toString())
        assertEquals(1, report.failed, report.toString())
    }

    @Test
    fun validButUnsupportedOrOverBudgetModulesCannotPassAnInvalidAssertion(): Unit = runBlocking {
        val threads = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0, 5, 4, 1, 3, 1, 1)
        val manyLocals = byteArrayOf(
            0, 0x61, 0x73, 0x6d, 1, 0, 0, 0,
            1, 4, 1, 0x60, 0, 0, 3, 2, 1, 0,
            // One function with 50,001 i32 locals.
            10, 8, 1, 6, 1, 0xd1.toByte(), 0x86.toByte(), 3, 0x7f, 0x0b,
        )
        assertFailsWith<UnsupportedFeature> { Module.decode(threads) }
        assertFailsWith<LimitExceeded> { Module.decode(manyLocals) }
        val assets = mapOf("threads" to threads, "locals" to manyLocals)
        val script = WastScript("invalid.wast", listOf(
            WastCommand.AssertInvalid(1, "threads", "type mismatch"),
            WastCommand.AssertInvalid(2, "locals", "type mismatch"),
        ))
        val report = WastRunner(TckAssetLoader { assets.getValue(it) }).run(script)
        assertEquals(2, report.failed, report.toString())
    }

    @Test
    fun instantiationAssertionsRequireTheExpectedTrapAfterSuccessfulLinking(): Unit = runBlocking {
        val assets = mapOf(
            "link" to WatComposer.compose("""(module (import "absent" "f" (func)))"""),
            "start" to WatComposer.compose("""(module (func unreachable) (start 0))"""),
            "data" to WatComposer.compose("""(module (memory 0) (data (i32.const 0) "x"))"""),
        )
        val commands = listOf(
            WastCommand.AssertUninstantiable(1, "link", "unreachable"),
            WastCommand.AssertUninstantiable(2, "start", "out of bounds memory access"),
            WastCommand.AssertUninstantiable(3, "data", "unreachable"),
            WastCommand.AssertUninstantiable(4, "start", "unreachable"),
            WastCommand.AssertUninstantiable(5, "data", "out of bounds memory access"),
            WastCommand.AssertUnlinkable(6, "link", "unknown import"),
        )
        val report = WastRunner(TckAssetLoader { assets.getValue(it) }).run(WastScript("start.wast", commands))
        assertEquals(
            listOf(1, 2, 3),
            report.results.filter { it.outcome == TckOutcome.Failed }.map { it.line },
            report.toString(),
        )
    }

    @Test
    fun unknownAndIncompatibleImportsAreDistinctFailures(): Unit = runBlocking {
        val assets = mapOf(
            "missing" to WatComposer.compose("""(module (import "spectest" "missing" (func)))"""),
            "wrong-kind" to WatComposer.compose("""(module (import "spectest" "global_i32" (func)))"""),
            "wrong-type" to WatComposer.compose("""(module (import "spectest" "print_i32" (func)))"""),
        )
        val commands = listOf(
            WastCommand.AssertUnlinkable(1, "wrong-kind", "unknown import"),
            WastCommand.AssertUnlinkable(2, "wrong-type", "unknown import"),
            WastCommand.AssertUnlinkable(3, "missing", "incompatible import type"),
            WastCommand.AssertUnlinkable(4, "wrong-kind", "incompatible import"),
            WastCommand.AssertUnlinkable(5, "wrong-type", "incompatible import type"),
            WastCommand.AssertUnlinkable(6, "missing", "unknown import"),
        )
        val report = WastRunner(TckAssetLoader { assets.getValue(it) }).run(WastScript("link.wast", commands))
        assertEquals(
            listOf(1, 2, 3),
            report.results.filter { it.outcome == TckOutcome.Failed }.map { it.line },
            report.toString(),
        )
    }

    @Test
    fun exhaustionMustMatchTheRequestedResource(): Unit = runBlocking {
        val module = WatComposer.compose("""(module (func (export "f") unreachable))""")
        val action = WastAction.Invoke(null, "f", emptyList())
        val script = WastScript("exhaustion.wast", listOf(
            WastCommand.Module(1, "module"),
            WastCommand.AssertExhaustion(2, action, "call stack exhausted"),
            WastCommand.AssertExhaustion(3, action, "out of fuel"),
        ))
        val report = WastRunner(
            TckAssetLoader { module },
            storeFactory = { Store(StoreConfig(fuelEnabled = true, initialFuel = 0)) },
        ).run(script)
        assertEquals(
            listOf(2),
            report.results.filter { it.outcome == TckOutcome.Failed }.map { it.line },
            report.toString(),
        )
    }

    @Test
    fun trapMessagesCannotBeSatisfiedByAnEmptyStringOrArbitrarySubstring(): Unit = runBlocking {
        val module = WatComposer.compose("""(module (func (export "boom") unreachable))""")
        val action = WastAction.Invoke(null, "boom", emptyList())
        val script = WastScript("traps.wast", listOf(
            WastCommand.Module(1, "module"),
            WastCommand.AssertTrap(2, action, ""),
            WastCommand.AssertTrap(3, action, "reach"),
            WastCommand.AssertTrap(4, action, "unreachable parent"),
            WastCommand.AssertExhaustion(5, action, "unreachable"),
            WastCommand.AssertTrap(6, action, "unreachable"),
        ))
        val report = WastRunner(TckAssetLoader { module }).run(script)
        assertEquals(
            listOf(2, 3, 4, 5),
            report.results.filter { it.outcome == TckOutcome.Failed }.map { it.line },
            report.toString(),
        )
    }

    @Test
    fun omittedReferenceResultsCheckNonNullShapeAndExplicitIdentitiesAreExact() {
        val array = Value.Ref.Gc(ArrayObject(null, 0, StorageType.I8, 0))
        val struct = Value.Ref.Gc(StructObject(null, 1, StructType(emptyList())))
        val i31 = Value.Ref.I31(24)
        val external = Value.Ref.Extern(7)
        val internal = Value.Ref.AnyExtern(external)
        val shapeMatches = mapOf(
            "arrayref" to listOf(array),
            "structref" to listOf(struct),
            "eqref" to listOf(array, struct, i31),
            "i31ref" to listOf(i31),
            "externref" to listOf(external),
            "anyref" to listOf(array, struct, i31, internal),
        )
        for ((type, matches) in shapeMatches) {
            for (ref in listOf(array, struct, i31, external, internal, Value.NULL_GC, Value.NULL_EXTERN)) {
                assertEquals(ref in matches, WastValue(type).matches(ref), "$type vs $ref")
                val nullRef = if (type == "externref") Value.NULL_EXTERN else Value.NULL_GC
                assertEquals(ref == nullRef, WastValue(type, "null").matches(ref), "$type vs $ref")
            }
        }
        assertEquals(internal, WastValue("anyref", "7").toRuntimeValue())
        assertTrue(WastValue("anyref", "7").matches(internal))
        assertFalse(WastValue("anyref", "8").matches(internal))
        assertFalse(WastValue("externref", "7").matches(internal))
        assertFalse(WastValue("i31ref", "7").matches(i31))
    }

    @Test
    fun malformedTextAssertionsRequireARealSyntaxError() = runBlocking {
        val assets = mapOf(
            "valid.wat" to "(func)".encodeToByteArray(),
            "invalid.wat" to "(func (result i32) (param i32))".encodeToByteArray(),
            "bad-utf8.wat" to byteArrayOf(0xff.toByte()),
            "invalid-semantics.wat" to "(func (result i32))".encodeToByteArray(),
        )
        val commands = (assets.keys + "missing.wat").mapIndexed { index, file ->
            WastCommand.AssertMalformed(index + 1, file, "malformed text", "text")
        }
        val report = WastRunner(TckAssetLoader { assets.getValue(it) }).run(WastScript("a.wast", commands))
        assertEquals(
            listOf(TckOutcome.Failed, TckOutcome.Passed, TckOutcome.Passed, TckOutcome.Failed, TckOutcome.Failed),
            report.results.map { it.outcome },
        )
    }

    @Test
    fun alternativesInsideATupleAcceptOnlyListedValues() {
        val script = WastScript.parse("""
          {"source_filename":"choice.wast","commands":[{"type":"assert_return","line":2,
           "action":{"type":"invoke","field":"f","args":[]},
           "expected":[{"type":"i32","value":"1"},
                       {"type":"either","values":[{"type":"i32","value":"0"},{"type":"i32","value":"42"}]}]}]}
        """)
        val choice = (script.commands.single() as WastCommand.AssertReturn).expected.last()
        assertEquals(true, choice.matches(Value.I32(0)))
        assertEquals(true, choice.matches(Value.I32(42)))
        assertEquals(false, choice.matches(Value.I32(1)))
        assertEquals(false, choice.matches(Value.I64(42)))
    }

    @Test
    fun definitionsAreScriptLocalAndCreateIndependentInstances() = runBlocking {
        val binary = WatComposer.compose(
            """
            (module
              (global (export "value") (mut i32) (i32.const 0))
              (func (export "change") (global.set 0 (i32.const 7))))
            """.trimIndent(),
        )
        var loads = 0
        val runner = WastRunner(TckAssetLoader {
            assertEquals("module.wasm", it)
            loads++
            binary
        })
        val script = WastScript.parse(
            """
            {"source_filename":"instance.wast","commands":[
              {"type":"module_definition","name":"M","filename":"input.wat","binary_filename":"module.wasm"},
              {"type":"module_instance","module":"M","instance":"A"},
              {"type":"action","action":{"type":"invoke","field":"change","args":[]}},
              {"type":"module_instance","instance":"B"},
              {"type":"assert_return","action":{"type":"get","field":"value"},"expected":[{"type":"i32","value":"0"}]},
              {"type":"assert_return","action":{"type":"get","module":"A","field":"value"},"expected":[{"type":"i32","value":"7"}]}
            ]}
            """.trimIndent(),
        )
        runner.run(script).requireSuccess()
        assertEquals(1, loads)
        val missing = runner.run(WastScript("new.wast", listOf(script.commands[1], script.commands[3])))
        assertEquals(2, missing.failed)
    }

    @Test
    fun largeTableDefinitionsDoNotAuthorizeUnboundedAllocations() = runBlocking {
        val binary = WatComposer.compose("(module (table 0xffff_ffff funcref))")
        val commands = listOf(
            WastCommand.ModuleDefinition(1, "table.wasm", null),
            WastCommand.ModuleInstance(2, null, null),
        )
        val report = WastRunner(TckAssetLoader { binary }).run(WastScript("table.wast", commands))
        assertEquals(listOf(TckOutcome.Passed, TckOutcome.Failed), report.results.map { it.outcome })
        assertTrue(report.results.last().detail.orEmpty().contains("allocation limit"))
    }

    @Test
    fun fullAddressWidthDeclarationsStillRespectTheHarnessAllocationBounds() = runBlocking {
        val header = byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0)
        val table64 = header + byteArrayOf(4, 13, 1, 0x70, 4) + ByteArray(9) { -1 } + byteArrayOf(1)
        val memory64 = header + byteArrayOf(5, 9, 1, 4) + ByteArray(6) { -128 } + byteArrayOf(0x40)
        for (binary in listOf(table64, memory64)) {
            val commands = listOf(
                WastCommand.ModuleDefinition(1, "large.wasm", null),
                WastCommand.ModuleInstance(2, null, null),
            )
            val report = WastRunner(TckAssetLoader { binary }).run(WastScript("width.wast", commands))
            assertEquals(listOf(TckOutcome.Passed, TckOutcome.Failed), report.results.map { it.outcome })
            assertTrue(report.results.last().detail.orEmpty().contains("allocation limit"))
        }
    }

    @Test
    fun runnerRethrowsCoroutineCancellation() = runBlocking {
        val cancellation = CancellationException("cancelled by test")
        val script = WastScript(
            "cancelled.wast",
            listOf(WastCommand.Module(1, "cancelled.wasm")),
        )

        val thrown = assertFailsWith<CancellationException> {
            WastRunner(
                assets = TckAssetLoader { throw cancellation },
            ).run(script)
        }
        assertEquals(cancellation, thrown)
    }

    @Test
    fun parsesEveryWabtCommandKind() {
        val script = WastScript.parse(
            """
            {
              "source_filename": "core/example.wast",
              "commands": [
                {"type":"module","line":1,"filename":"example.0.wasm","name":"${'$'}m"},
                {"type":"register","line":2,"name":"${'$'}m","as":"M"},
                {"type":"action","line":3,"action":{"type":"invoke","module":"${'$'}m","field":"noop","args":[]}},
                {"type":"assert_return","line":4,"action":{"type":"get","field":"g"},"expected":[{"type":"i32","value":"1"}]},
                {"type":"assert_trap","line":5,"action":{"type":"invoke","field":"trap","args":[]},"text":"unreachable"},
                {"type":"assert_exhaustion","line":6,"action":{"type":"invoke","field":"recurse","args":[]},"text":"call stack exhausted"},
                {"type":"assert_exception","line":7,"action":{"type":"invoke","field":"throw","args":[]}},
                {"type":"assert_malformed","line":8,"filename":"bad.0.wasm","module_type":"binary","text":"magic header not detected"},
                {"type":"assert_invalid","line":9,"filename":"bad.1.wasm","text":"type mismatch"},
                {"type":"assert_unlinkable","line":10,"filename":"bad.2.wasm","text":"unknown import"},
                {"type":"assert_uninstantiable","line":11,"filename":"bad.3.wasm","text":"out of bounds memory access"}
              ]
            }
            """.trimIndent(),
        )

        assertEquals("core/example.wast", script.sourceFilename)
        assertEquals(11, script.commands.size)
        assertIs<WastCommand.Module>(script.commands[0])
        assertIs<WastCommand.Register>(script.commands[1])
        assertIs<WastCommand.Action>(script.commands[2])
        assertIs<WastCommand.AssertReturn>(script.commands[3])
        assertIs<WastCommand.AssertTrap>(script.commands[4])
        assertIs<WastCommand.AssertExhaustion>(script.commands[5])
        assertIs<WastCommand.AssertException>(script.commands[6])
        assertIs<WastCommand.AssertMalformed>(script.commands[7])
        assertIs<WastCommand.AssertInvalid>(script.commands[8])
        assertIs<WastCommand.AssertUnlinkable>(script.commands[9])
        assertIs<WastCommand.AssertUninstantiable>(script.commands[10])
    }

    @Test
    fun jsonParserIsStrictAndPositionCarrying() {
        val parsed = Json.parse("{\"a\":[true,null,-1.25e2],\"s\":\"\\u03bb\"}")
        assertIs<JsonValue.Object>(parsed)
        val error = assertFailsWith<JsonSyntaxException> { Json.parse("{\"a\": 1, \"a\": 2}") }
        assertTrue(error.offset > 0)
    }

    @Test
    fun exclusionsRequireIssueLinksAndMatchOptionalLines() {
        val exclusions = TckExclusions.parse(
            "simd",
            """
            # tracked SIMD gap
            simd_i32x4.wast:17 https://github.com/heapy/kwasm/issues/17
            relaxed_simd.wast https://github.com/heapy/kwasm/issues/18
            """.trimIndent(),
        )
        assertEquals(2, exclusions.entries.size)
        assertEquals(17, exclusions.find("core/simd_i32x4.wast", 17)?.line)
        assertNull(exclusions.find("core/simd_i32x4.wast", 18))
        assertTrue(exclusions.find("relaxed_simd.wast", 99) != null)
        assertFailsWith<IllegalArgumentException> {
            TckExclusions.parse("threads", "threads.wast no-ticket")
        }
    }

    @Test
    fun tckReferenceConstantsPreserveTheirNullHierarchy() {
        assertEquals(Value.NULL_FUNC, WastValue("funcref", "null").toRuntimeValue())
        assertEquals(Value.NULL_EXTERN, WastValue("externref", "null").toRuntimeValue())
        assertEquals(Value.NULL_EXN, WastValue("exnref", "null").toRuntimeValue())
        assertEquals(Value.NULL_GC, WastValue("ref.null", "any").toRuntimeValue())

        val indexedFunctionModule = Module.decode(
            WatComposer.compose("(module (type (func)))"),
        )
        assertEquals(
            Value.NULL_FUNC,
            WastValue("ref.null", "0").toRuntimeValue(
                RefType(HeapType.Index(0), nullable = true),
                indexedFunctionModule,
            ),
        )

        assertTrue(WastValue("ref.null", "exn").matches(Value.NULL_EXN))
        assertFalse(WastValue("ref.null", "exn").matches(Value.NULL_FUNC))
        assertTrue(WastValue("ref.i31", "17").matches(Value.Ref.I31(17)))
        assertTrue(WastValue("funcref", "0").matches(Value.Ref.Func(71)))
        assertFalse(WastValue("funcref", "0").matches(Value.NULL_FUNC))
        assertTrue(WastValue("funcref").matches(Value.Ref.Func(9)))
        assertFalse(WastValue("funcref").matches(Value.NULL_FUNC))
        assertTrue(WastValue("refnull").matches(Value.NULL_FUNC))
        assertFalse(WastValue("refnull").matches(Value.Ref.Func(9)))
        assertTrue(WastValue("nullfuncref").matches(Value.NULL_FUNC))
        assertFalse(WastValue("nullfuncref").matches(Value.NULL_EXTERN))
        assertTrue(WastValue("nullexternref").matches(Value.NULL_EXTERN))
        assertTrue(WastValue("nullexnref").matches(Value.NULL_EXN))
        assertTrue(WastValue("nullref").matches(Value.NULL_GC))
    }

    @Test
    fun runnerExecutesReturnsGetsTrapsAndRejectionAssertions() = runBlocking {
        val valid = WatComposer.compose(
            """
            (module
              (func (export "add") (param i32 i32) (result i32)
                local.get 0 local.get 1 i32.add)
              (func (export "boom") unreachable)
              (global i32 (i32.const 7))
              (export "g" (global 0)))
            """.trimIndent(),
        )
        val invalid = WatComposer.compose(
            """(module (func (result i32) i64.const 0))""",
        )
        val unlinkable = WatComposer.compose(
            """(module (type (func)) (import "missing" "function" (func (type 0))))""",
        )
        val assets = mapOf(
            "valid.wasm" to valid,
            "malformed.wasm" to byteArrayOf(0, 1, 2),
            "invalid.wasm" to invalid,
            "unlinkable.wasm" to unlinkable,
        )
        val script = WastScript(
            "runner.wast",
            listOf(
                WastCommand.Module(1, "valid.wasm"),
                WastCommand.AssertReturn(
                    2,
                    WastAction.Invoke(null, "add", listOf(WastValue("i32", "20"), WastValue("i32", "22"))),
                    listOf(WastValue("i32", "42")),
                ),
                WastCommand.AssertReturn(3, WastAction.Get(null, "g"), listOf(WastValue("i32", "7"))),
                WastCommand.AssertTrap(4, WastAction.Invoke(null, "boom", emptyList()), "unreachable"),
                WastCommand.AssertMalformed(5, "malformed.wasm", "bad magic"),
                WastCommand.AssertInvalid(6, "invalid.wasm", "type mismatch"),
                WastCommand.AssertUnlinkable(7, "unlinkable.wasm", "unknown import"),
            ),
        )

        val report = WastRunner(TckAssetLoader { assets.getValue(it) }).run(script)
        report.requireSuccess()
        assertEquals(7, report.passed)
        assertEquals(0, report.failed)
    }

    @Test
    fun runnerRecognizesCallStackExhaustion() = runBlocking {
        val recursive = WatComposer.compose(
            """(module (func ${'$'}f (export "recurse") call ${'$'}f))""",
        )
        val script = WastScript(
            "exhaustion.wast",
            listOf(
                WastCommand.Module(1, "recursive.wasm"),
                WastCommand.AssertExhaustion(
                    2,
                    WastAction.Invoke(null, "recurse", emptyList()),
                    "call stack exhausted",
                ),
            ),
        )
        val runner = WastRunner(
            assets = TckAssetLoader { recursive },
            storeFactory = {
                Store(StoreConfig(limits = ExecutionLimits(maxFrames = 8, maxValueStackSlots = 128)))
            },
        )
        runner.run(script).requireSuccess()
    }

    @Test
    fun repeatedScriptsOwnTheirStoreSpectestStorageAndRegistrations() = runBlocking {
        val assets = mapOf(
            "guest" to WatComposer.compose("""
                (module
                  (import "spectest" "memory" (memory 1 2))
                  (func (export "increment") (result i32)
                    i32.const 0 i32.load
                    i32.const 0 i32.const 1 i32.store))
            """.trimIndent()),
            "consumer" to WatComposer.compose("""(module (import "state" "increment" (func (result i32))))"""),
        )
        val stores = mutableListOf<Store>()
        val runner = WastRunner(
            TckAssetLoader(assets::getValue),
            storeFactory = { Store().also { stores += it } },
        )
        fun increment(module: String?) = WastAction.Invoke(module, "increment", emptyList())
        val script = WastScript("own.wast", listOf(
            WastCommand.AssertUnlinkable(1, "consumer", "unknown import"),
            WastCommand.Module(2, "guest", name = "guest"),
            WastCommand.Register(3, "guest", "state"),
            WastCommand.Module(4, "consumer"),
            WastCommand.AssertReturn(5, increment("guest"), listOf(WastValue("i32", "0"))),
        ))
        repeat(2) { runner.run(script).requireSuccess() }
        val stale = runner.run(WastScript("empty.wast", listOf(
            WastCommand.Action(1, increment("guest")),
            WastCommand.Action(2, increment(null)),
        )))
        assertEquals(2, stale.failed)
        assertEquals(3, stores.size)
        assertTrue(stores.all { it.job.isCancelled })
    }

    @Test
    fun registrationsLinkGuestExportsIntoLaterModules() = runBlocking {
        val producer = WatComposer.compose(
            """
            (module
              (func (export "inc") (param i32) (result i32)
                local.get 0 i32.const 1 i32.add))
            """.trimIndent(),
        )
        val consumer = WatComposer.compose(
            """
            (module
              (type (func (param i32) (result i32)))
              (import "math" "inc" (func ${'$'}inc (type 0)))
              (func (export "run") (param i32) (result i32)
                local.get 0 call ${'$'}inc))
            """.trimIndent(),
        )
        val assets = mapOf("producer.wasm" to producer, "consumer.wasm" to consumer)
        val script = WastScript(
            "linking.wast",
            listOf(
                WastCommand.Module(1, "producer.wasm", name = "${'$'}producer"),
                WastCommand.Register(2, "${'$'}producer", "math"),
                WastCommand.Module(3, "consumer.wasm"),
                WastCommand.AssertReturn(
                    4,
                    WastAction.Invoke(null, "run", listOf(WastValue("i32", "41"))),
                    listOf(WastValue("i32", "42")),
                ),
            ),
        )
        var storesCreated = 0
        WastRunner(
            assets = TckAssetLoader(assets::getValue),
            storeFactory = {
                storesCreated++
                Store()
            },
        ).run(script).requireSuccess()
        assertEquals(1, storesCreated)
    }

    @Test
    fun decoderFuzzSmokeIsDeterministicAndTotalForBoundedInputs() {
        val first = DecoderFuzzDriver.run(seed = 123u, iterations = 200, maximumInputBytes = 128)
        val second = DecoderFuzzDriver.run(seed = 123u, iterations = 200, maximumInputBytes = 128)
        assertEquals(first, second)
        assertEquals(200, first.decoded + first.rejectedAtDecode + first.rejectedAtValidation)
    }

    @Test
    fun differentialDriverReportsAndMinimizesDivergence() = runBlocking {
        val driver = DifferentialDriver(
            mapOf(
                "a" to DifferentialEngine { _, _ -> DifferentialResult.Returned(listOf("i32:1")) },
                "b" to DifferentialEngine { _, _ -> DifferentialResult.Returned(listOf("i32:2")) },
            ),
        )
        assertTrue(driver.compare(byteArrayOf(1, 2), DifferentialInvocation("f")) != null)
        val minimized = driver.minimize(byteArrayOf(0, 1, 2, 3)) { bytes -> 3 in bytes }
        assertTrue(minimized.contentEquals(byteArrayOf(3)))
    }

    @Test
    fun differentialDriverIgnoresAbstainedEnginesWhenOthersAgree() = runBlocking {
        // An abstained engine (e.g. wasm3 on float results) must never be the
        // sole cause of a divergence: when all non-abstained engines agree,
        // compare returns null even if an abstained engine is present.
        val driver = DifferentialDriver(
            mapOf(
                "kwasm" to DifferentialEngine { _, _ -> DifferentialResult.Returned(listOf("i32:5")) },
                "wasmtime-46" to DifferentialEngine { _, _ -> DifferentialResult.Returned(listOf("i32:5")) },
                "wasm3-0.5.0" to DifferentialEngine { _, _ ->
                    DifferentialResult.Abstained("wasm3-prints-float-with-lossy-precision")
                },
            ),
        )
        assertNull(driver.compare(byteArrayOf(1, 2), DifferentialInvocation("f")))
    }

    @Test
    fun differentialDriverStillDivergesWhenAbstainedEnginesFlankDisagreement() = runBlocking {
        // Abstention does not mask a real divergence between non-abstained engines.
        val driver = DifferentialDriver(
            mapOf(
                "kwasm" to DifferentialEngine { _, _ -> DifferentialResult.Returned(listOf("i32:5")) },
                "wasmtime-46" to DifferentialEngine { _, _ -> DifferentialResult.Returned(listOf("i32:6")) },
                "wasm3-0.5.0" to DifferentialEngine { _, _ ->
                    DifferentialResult.Abstained("wasm3-prints-float-with-lossy-precision")
                },
            ),
        )
        val divergence = driver.compare(byteArrayOf(1, 2), DifferentialInvocation("f"))
        assertNotNull(divergence)
        // The abstained outcome is still recorded in the divergence map for evidence.
        assertTrue(divergence.outcomes["wasm3-0.5.0"] is DifferentialResult.Abstained)
    }

    @Test
    fun continuationPropertyComparesRestoredAndUninterruptedResults() = runBlocking {
        val property = object : ContinuationProperty<Int, Int, Int> {
            override suspend fun start(): Int = 0
            override suspend fun runSteps(state: Int, steps: Int): Int = state + steps
            override suspend fun snapshot(state: Int): Int = state
            override suspend fun restore(snapshot: Int): Int = snapshot
            override suspend fun finish(state: Int): Int = state + (100 - state)
        }
        val results = ContinuationPropertyDriver.check(property, 37)
        assertEquals(100 to 100, results)
    }
}

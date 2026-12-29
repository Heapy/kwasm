package io.heapy.kwasm

import io.heapy.kwasm.binary.ByteReader
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Instr.Load
import io.heapy.kwasm.binary.Instr.Simd
import io.heapy.kwasm.binary.SimdImmediate
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.LimitExceeded
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.binary.ValidationException
import io.heapy.kwasm.binary.WasmDecodeException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DecoderTest {
    @Test
    fun emptyModuleIsValidatedAndRetainsExactBytes() {
        val bytes = wasm()
        val module = Module.decode(bytes)

        assertContentEquals(bytes, module.encodedBytes())
        bytes[0] = 1
        assertEquals(0, module.encodedBytes()[0])
    }

    @Test
    fun decodeErrorsCarryTheExactBinaryOffset() {
        assertEquals(
            0,
            assertFailsWith<WasmDecodeException> {
                Module.decode(byteArrayOf(1, 2, 3, 4, 1, 0, 0, 0))
            }.offset,
        )
        assertEquals(
            8,
            assertFailsWith<WasmDecodeException> {
                Module.decode(wasm(unknownSection = true))
            }.offset,
        )
        assertEquals(
            11,
            assertFailsWith<WasmDecodeException> {
                Module.decode(WASM_HEADER + byteArrayOf(0, 2, 1, 0xFF.toByte()))
            }.offset,
        )
    }

    @Test
    fun reservedOpcodesBetweenFamiliesRemainMalformedInNestedCode() {
        val reserved = listOf(0x16, 0x17, 0x1d, 0x1e, 0x27, 0xff) + (0xc5..0xcf) + (0xd7..0xdf) + (0xe7..0xfa)
        for (opcode in reserved) {
            val instructions = byteArrayOf(0x02, 0x40, 0x01, opcode.toByte(), 0x0b)
            val failure = assertFailsWith<WasmDecodeException>("opcode 0x${opcode.toString(16)}") {
                Module.decode(moduleWithFunction(instructions))
            }
            assertTrue("unknown opcode 0x${opcode.toString(16)}" in failure.message.orEmpty())
        }
    }

    @Test
    fun lebReadersRejectUnusedBitsAndOverlongRepresentations() {
        assertFailsWith<WasmDecodeException> {
            ByteReader(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10))
                .readU32()
        }
        assertFailsWith<WasmDecodeException> {
            ByteReader(
                byteArrayOf(
                    0x80.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                    0x80.toByte(),
                    0,
                ),
            ).readU32()
        }
        assertFailsWith<WasmDecodeException> {
            ByteReader(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x20))
                .readS33()
        }
    }

    @Test
    fun dataCountHasItsSpecifiedPositionBeforeCode() {
        val bytes = WASM_HEADER +
            section(1, byteArrayOf(1, 0x60, 0, 0)) +
            section(3, byteArrayOf(0)) +
            section(12, byteArrayOf(0)) +
            section(10, byteArrayOf(0)) +
            section(11, byteArrayOf(0))

        assertEquals(0, Module.decode(bytes).dataCount)
    }

    @Test
    fun aNonEmptyFunctionSectionRequiresACodeSection() {
        val bytes = WASM_HEADER +
            section(1, byteArrayOf(1, 0x60, 0, 0)) +
            section(3, byteArrayOf(1, 0))

        assertFailsWith<WasmDecodeException> { Module.decode(bytes) }
    }

    @Test
    fun totalLocalCountBeyondU32IsMalformedBeforeHostLimitsApply() {
        val localDeclarations =
            byteArrayOf(2) +
                u32(UInt.MAX_VALUE) + byteArrayOf(0x7F) +
                u32(2u) + byteArrayOf(0x7E)
        val body = localDeclarations + byteArrayOf(0x0B)
        val bytes = WASM_HEADER +
            section(1, byteArrayOf(1, 0x60, 0, 0)) +
            section(3, byteArrayOf(1, 0)) +
            section(10, byteArrayOf(1) + u32(body.size.toUInt()) + body)

        assertFailsWith<WasmDecodeException> { Module.decode(bytes) }
    }

    @Test
    fun simdConstantsDecodeWhileAtomicFencesRemainUnsupported() {
        val simdBody =
            byteArrayOf(0xFD.toByte(), 0x0C) + ByteArray(16) + byteArrayOf(0x1A)
        Module.decode(moduleWithFunction(simdBody))

        val atomicFence = assertFailsWith<UnsupportedFeature> {
            Module.decode(moduleWithFunction(byteArrayOf(0xFE.toByte(), 0x03, 0x00)))
        }
        assertEquals("threads", atomicFence.feature)
    }

    @Test
    fun simdOpcodeSpaceAndOperandLengthsFollowWg30() {
        // Reserved holes in wg-3.0 interpreter/binary/decode.ml, arm 0xfd.
        val holes = setOf(
            0x9a, 0xa2, 0xa5, 0xa6, 0xaf, 0xb0, 0xb2, 0xb3, 0xb4, 0xbb,
            0xc2, 0xc5, 0xc6, 0xcf, 0xd0, 0xd2, 0xd3, 0xd4, 0xe2, 0xee,
        )
        val core = SimdOperator.entries.filterNot { it.halfPrecision }
        val halves = SimdOperator.entries.filter { it.halfPrecision }
        assertEquals((0..0x113).toSet() - holes, core.map { it.subOpcode }.toSet())
        assertEquals((0x120..0x122) + (0x130..0x14b) + (0x14e..0x14f), halves.map { it.subOpcode })
        assertEquals(256 + 33, SimdOperator.entries.distinctBy { it.mnemonic }.size)
        for (code in holes + listOf(0x114, 0x123, 0x14c, 0x14d, 0x150, 0x200, 0x10013, Int.MAX_VALUE)) {
            assertFailsWith<WasmDecodeException> {
                Module.decode(moduleWithFunction(byteArrayOf(0xfd.toByte()) + u32(code.toUInt())))
            }
        }
        for (op in SimdOperator.entries) {
            val size = when (op.immediate) {
                SimdImmediate.CONSTANT, SimdImmediate.SHUFFLE -> 16
                SimdImmediate.MEMORY -> 2
                SimdImmediate.MEMORY_LANE -> 3
                SimdImmediate.LANE -> 1
                SimdImmediate.NONE -> continue
            }
            val prefix = byteArrayOf(0xfd.toByte()) + u32(op.subOpcode.toUInt())
            for (i in 0 until size) assertFailsWith<WasmDecodeException>("$op, $i") {
                Module.decode(moduleWithFunction(prefix + ByteArray(i)))
            }
        }
    }

    @Test
    fun decodedVectorConstantDoesNotAliasTheBytes() {
        val raw = byteArrayOf(0xfd.toByte(), 0x0c) + ByteArray(16) { it.toByte() } + byteArrayOf(0x1a)
        val encoded = moduleWithFunction(raw)
        val module = Module.decode(encoded)
        encoded.fill(0)
        val constant = assertIs<Simd.Constant>(module.functions.single().body.first())
        assertEquals(0x0706050403020100L, constant.low)
        assertEquals(0x0f0e0d0c0b0a0908L, constant.high)
    }

    @Test
    fun bothExceptionEncodingsDeliverTheWholeVector(): Unit = runBlocking {
        val types = section(1, byteArrayOf(2, 0x60, 1, 0x7b, 0, 0x60, 0, 1, 0x7b))
        val header = WASM_HEADER + types + section(3, byteArrayOf(1, 1)) + section(13, byteArrayOf(1, 0, 0))
        val bytes = ByteArray(16) { (it * 17).toByte() }
        val body = byteArrayOf(0xfd.toByte(), 0x0c) + bytes + byteArrayOf(0x08, 0)
        val standard = byteArrayOf(0x1f, 0x7b, 1, 0, 0, 0) + body + byteArrayOf(0x0b)
        val legacy = byteArrayOf(0x06, 0x7b) + body + byteArrayOf(0x07, 0, 0x0b)
        for (handler in listOf(standard, legacy)) {
            val guest = Instance(Module.decode(header + codeSection(handler)))
            assertEquals(listOf(Value.V128(bytes)), guest.invokeFunction(0))
        }
    }

    @Test
    fun truncatedSimdImmediateIsMalformedInsteadOfUnsupported() {
        val truncatedConst =
            byteArrayOf(0xFD.toByte(), 0x0C) + ByteArray(15)

        assertFailsWith<WasmDecodeException> {
            Module.decode(moduleWithFunction(truncatedConst))
        }
    }

    @Test
    fun multiMemoryMemargRetainsMemoryIndexAnd64BitOffset() {
        val typeSection = section(1, byteArrayOf(1, 0x60, 0, 1, 0x7F))
        val functionSection = section(3, byteArrayOf(1, 0))
        val memorySection = section(5, byteArrayOf(2, 0, 1, 4, 1))
        val body = byteArrayOf(
            0x42,
            0,
            0x28,
            0x40,
            1,
            0x80.toByte(),
            0x80.toByte(),
            0x80.toByte(),
            0x80.toByte(),
            0x10,
        )
        val codeSection = codeSection(body)
        val module = Module.decode(WASM_HEADER + typeSection + functionSection + memorySection + codeSection)

        val load = assertIs<Load>(module.functions.single().body.last())
        assertEquals(1, load.memoryIndex)
        assertEquals(0x1_0000_0000uL, load.offset)
    }

    @Test
    fun configuredLimitsAreCheckedBeforeLargeStructuralAllocation() {
        val body = ByteArray(16) { 0x01 }
        val failure = assertFailsWith<LimitExceeded> {
            Module.decode(
                moduleWithFunction(body),
                ModuleValidationLimits(maxFunctionBodySizeBytes = 8),
            )
        }

        assertEquals("function body size", failure.limit)
        assertTrue(failure.actual > failure.maximum)
    }

    @Test
    fun malformedMutabilityAndSharedLimitsAreDecodeErrors() {
        val badGlobal =
            WASM_HEADER + section(6, byteArrayOf(1, 0x7F, 2, 0x41, 0, 0x0B))
        assertFailsWith<WasmDecodeException> { Module.decode(badGlobal) }

        val sharedWithoutMaximum =
            WASM_HEADER + section(5, byteArrayOf(1, 2, 1))
        assertFailsWith<WasmDecodeException> { Module.decode(sharedWithoutMaximum) }
    }

    @Test
    fun onlyConcreteHeapIndicesCanBePadded() {
        // ref.null func versus a two-byte signed LEB with the same numeric value.
        val refNull = 0xd0.toByte()
        Module.decode(moduleWithFunction(byteArrayOf(refNull, 0x70, 0x1a)))
        Module.decode(moduleWithFunction(byteArrayOf(refNull, 0x80.toByte(), 0, 0x1a)))
        for (type in 0x69..0x74) {
            val padded = byteArrayOf((type or 0x80).toByte(), 0x7f)
            assertFailsWith<WasmDecodeException> {
                Module.decode(moduleWithFunction(byteArrayOf(refNull) + padded + byteArrayOf(0x1a)))
            }
            assertFailsWith<WasmDecodeException> {
                Module.decode(WASM_HEADER + section(1, byteArrayOf(1, 0x60, 1, 0x63) + padded + byteArrayOf(0)))
            }
        }
    }

    @Test
    fun recursiveGcTypesAndInstructionsDecodeValidateAndExecute(): Unit = runBlocking {
        val typeSection = section(
            1,
            byteArrayOf(
                1, // one recursion group
                0x4E, 2, // rec with two definitions
                0x5F, 1, 0x7F, 0, // struct { immutable i32 }
                0x60, 0, 1, 0x7F, // () -> i32
            ),
        )
        val functionSection = section(3, byteArrayOf(1, 1))
        val code = codeSection(
            byteArrayOf(
                0x41, 42,
                0xFB.toByte(), 0, 0, // struct.new type 0
                0xFB.toByte(), 2, 0, 0, // struct.get type 0 field 0
            ),
        )
        val module = Module.decode(WASM_HEADER + typeSection + functionSection + code)

        assertEquals(2, module.types.size)
        assertIs<StructType>(module.types[0])
        assertIs<FuncType>(module.types[1])
        assertEquals(listOf(Value.I32(42)), Instance(module).invokeFunction(0))
    }

    @Test
    fun standardizedAndLegacyExceptionEncodingsDecodeAndExecute(): Unit = runBlocking {
        val types = section(
            1,
            byteArrayOf(
                2,
                0x60, 1, 0x7F, 0,
                0x60, 0, 1, 0x7F,
            ),
        )
        val functions = section(3, byteArrayOf(1, 1))
        val tags = section(13, byteArrayOf(1, 0, 0))
        val standardized = codeSection(
            byteArrayOf(
                0x1F, 0x7F,
                1, 0, 0, 0,
                0x41, 42,
                0x08, 0,
                0x0B,
            ),
        )
        val legacy = codeSection(
            byteArrayOf(
                0x06, 0x7F,
                0x41, 23,
                0x08, 0,
                0x07, 0,
                0x0B,
            ),
        )

        val standardizedModule = Module.decode(WASM_HEADER + types + functions + tags + standardized)
        val legacyModule = Module.decode(WASM_HEADER + types + functions + tags + legacy)
        assertEquals(
            listOf(Value.I32(42)),
            Instance(standardizedModule).invokeFunction(0),
        )
        assertEquals(listOf(Value.I32(23)), Instance(legacyModule).invokeFunction(0))
    }

    @Test
    fun structuredInstructionsUseBoundedHeapFramesInsteadOfTheHostStack() {
        val acceptedDepth = 128
        val acceptedBody =
            ByteArray(acceptedDepth * 2) { index ->
                if (index % 2 == 0) 0x02 else 0x40
            } + ByteArray(acceptedDepth) { 0x0B }
        Module.decode(
            moduleWithFunction(acceptedBody),
            ModuleValidationLimits(maxControlNesting = acceptedDepth.toLong()),
        )

        val rejectedDepth = 513
        val rejectedBody =
            ByteArray(rejectedDepth * 2) { index ->
                if (index % 2 == 0) 0x02 else 0x40
            } + ByteArray(rejectedDepth) { 0x0B }
        val failure = assertFailsWith<LimitExceeded> {
            Module.decode(
                moduleWithFunction(rejectedBody),
                ModuleValidationLimits(maxControlNesting = 512),
            )
        }
        assertEquals("control nesting", failure.limit)
        assertEquals(513, failure.actual)
    }

    @Test
    fun deeplyNestedControlsRespectTheConfiguredLimitThroughValidationAndExecution(): Unit = runBlocking {
        val depth = 12_000
        val limits = ModuleValidationLimits(maxControlNesting = depth.toLong())
        val prefix = ByteArray(depth * 2) { if (it % 2 == 0) 0x02 else 0x40 }
        val suffix = ByteArray(depth) { 0x0B }
        val bytes = moduleWithFunction(prefix + byteArrayOf(0x01) + suffix)
        val module = Module.decode(bytes, limits)
        assertContentEquals(bytes, module.encodedBytes())
        assertEquals(emptyList(), Instance(module).invokeFunction(0))
        assertFailsWith<InvalidModule> {
            Module.decode(moduleWithFunction(prefix + byteArrayOf(0x1A) + suffix), limits)
        }
    }

    @Test
    fun revalidationCountsNestedAlternativeArmsAndExceptionHandlers() {
        // Loop, else arm, try_table and a legacy catch_all. Each group adds
        // four nested constructs, even though several bodies are empty.
        val group = byteArrayOf(
            0x03, 0x40,
            0x41, 0x00, 0x04, 0x40, 0x05,
            0x1F, 0x40, 0x00,
            0x06, 0x40, 0x19,
        )
        val count = 2_048
        val depth = count * 4
        val prefix = ByteArray(count * group.size) { group[it % group.size] }
        val suffix = ByteArray(depth) { 0x0B }
        val limits = ModuleValidationLimits(maxControlNesting = depth.toLong())
        val module = Module.decode(moduleWithFunction(prefix + suffix), limits)
        ModuleValidator.validate(module, limits)
        val rejected = assertFailsWith<LimitExceeded> {
            ModuleValidator.validate(module, limits.copy(maxControlNesting = depth - 1L))
        }
        assertEquals("control nesting", rejected.limit)
        assertEquals(depth.toLong(), rejected.actual)
        assertFailsWith<InvalidModule> {
            Module.decode(moduleWithFunction(prefix + byteArrayOf(0x1A) + suffix), limits)
        }
    }

    @Test
    fun oversizedPrefixedOpcodeIsAPositionedDecodeError() {
        val failure = assertFailsWith<WasmDecodeException> {
            Module.decode(
                moduleWithFunction(
                    byteArrayOf(
                        0xFB.toByte(),
                        0xFF.toByte(),
                        0xFF.toByte(),
                        0xFF.toByte(),
                        0xFF.toByte(),
                        0x0F,
                    ),
                ),
            )
        }

        assertTrue(failure.offset > 8)
        assertTrue(failure.message.orEmpty().contains("runtime integer range"))
    }

    @Test
    fun constantExpressionInstructionSetIsAValidationRule() {
        val globalWithNopInitializer =
            WASM_HEADER + section(
                6,
                byteArrayOf(
                    1,
                    0x7F,
                    0,
                    0x01,
                    0x0B,
                ),
            )

        assertFailsWith<InvalidModule> {
            Module.decode(globalWithNopInitializer)
        }
    }

    @Test
    fun dataCountConsistencyAndTagAttributesAreBinaryGrammarRules() {
        assertFailsWith<WasmDecodeException> {
            Module.decode(
                WASM_HEADER +
                    section(12, byteArrayOf(1)) +
                    section(11, byteArrayOf(0)),
            )
        }
        assertFailsWith<WasmDecodeException> {
            Module.decode(
                WASM_HEADER + section(13, byteArrayOf(1, 1, 0)),
            )
        }
    }

    @Test
    fun codeRequiresADataCountEvenWhenTheReferencedSegmentDoesNotExist() {
        for (prefix in listOf(
            byteArrayOf(0xfc.toByte(), 8), // memory.init
            byteArrayOf(0xfc.toByte(), 9), // data.drop
            byteArrayOf(0xfb.toByte(), 9, 0), // array.new_data
            byteArrayOf(0xfb.toByte(), 18, 0), // array.init_data
        )) {
            for (index in listOf(0u, 1u, UInt.MAX_VALUE)) {
                val suffix = if (prefix[0] == 0xfc.toByte() && prefix[1] == 8.toByte()) {
                    byteArrayOf(0)
                } else {
                    byteArrayOf()
                }
                val instruction = prefix + u32(index) + suffix
                val nested = byteArrayOf(2, 0x40, 0, 3, 0x40) + instruction + byteArrayOf(0x0b, 0x0b)
                val bytes = moduleWithFunction(nested)
                val failure = assertFailsWith<WasmDecodeException> { Module.decode(bytes) }
                assertTrue(failure.message.orEmpty().contains("data count section"), failure.message)
                assertEquals(bytes.size - 3 - suffix.size - u32(index).size, failure.offset)
            }
        }
    }

    @Test
    fun declaredZeroCountLeavesFullWidthDataIndicesForValidation() {
        val prefix = WASM_HEADER +
            section(1, byteArrayOf(1, 0x60, 0, 0)) +
            section(3, byteArrayOf(1, 0)) +
            section(12, byteArrayOf(0))
        for (index in listOf(0u, 0x8000_0000u, UInt.MAX_VALUE)) {
            val instruction = byteArrayOf(0xfc.toByte(), 9) + u32(index)
            val failure = assertFailsWith<InvalidModule> {
                Module.decode(prefix + codeSection(instruction))
            }
            assertTrue(failure.message.orEmpty().contains("index $index"), failure.message)
            assertFailsWith<WasmDecodeException> {
                Module.decode(prefix + codeSection(instruction + byteArrayOf(0xff.toByte())))
            }
        }
    }

    @Test
    fun mismatchedFullWidthDataCountIsMalformed() {
        for (count in listOf(0x8000_0000u, UInt.MAX_VALUE)) {
            val failure = assertFailsWith<WasmDecodeException> {
                Module.decode(WASM_HEADER + section(12, u32(count)))
            }
            assertTrue(failure.message.orEmpty().contains("data count $count"), failure.message)
        }
    }

    @Test
    fun dataInstructionsOutsideCodeStillReachConstantExpressionValidation() {
        val declaration = byteArrayOf(1, 0x7f, 0, 0xfc.toByte(), 9, 0, 0x0b)
        assertFailsWith<InvalidModule> {
            Module.decode(WASM_HEADER + section(6, declaration))
        }
    }

    @Test
    fun missingDataCountForOtherwiseValidDataIndexIsMalformed() {
        val bytes = WASM_HEADER +
            section(1, byteArrayOf(1, 0x60, 0, 0)) +
            section(3, byteArrayOf(1, 0)) +
            section(5, byteArrayOf(1, 0, 1)) +
            codeSection(byteArrayOf(0xFC.toByte(), 9, 0)) +
            section(11, byteArrayOf(1, 1, 1, 0x37))

        assertFailsWith<WasmDecodeException> { Module.decode(bytes) }
    }

    @Test
    fun wasm32LimitsUseTheWasm3U64GrammarBeforeValidation() {
        val tooLargeForWasm32 = 0x1_0000_0000uL
        val memorySection =
            section(5, byteArrayOf(1, 0) + u64(tooLargeForWasm32))

        assertFailsWith<ValidationException> {
            Module.decode(WASM_HEADER + memorySection)
        }
    }

    @Test
    fun fullWidthSignatureIndicesAreInvalidOnlyAfterCompleteDecoding() {
        for (index in listOf(0x8000_0000u, UInt.MAX_VALUE)) {
            for (opcode in listOf(0x11, 0x13, 0x14, 0x15)) {
                val signature = byteArrayOf(opcode.toByte()) + u32(index)
                val table = if (opcode == 0x11 || opcode == 0x13) byteArrayOf(0) else byteArrayOf()
                val failure = assertFailsWith<InvalidModule> {
                    Module.decode(moduleWithFunction(signature + table))
                }
                assertTrue(failure.message.orEmpty().contains("type index $index"), failure.message)
                // A later malformed opcode takes precedence over an unknown type.
                assertFailsWith<WasmDecodeException> {
                    Module.decode(moduleWithFunction(signature + table + byteArrayOf(0xff.toByte())))
                }
            }
        }
    }

    @Test
    fun fullWidthSignaturesInDeclarationsAreNotHostResourceLimits() {
        val max = u32(UInt.MAX_VALUE)
        for (declaration in listOf(
            section(2, byteArrayOf(1, 0, 0, 0) + max),
            section(2, byteArrayOf(1, 0, 0, 4, 0) + max),
            section(3, byteArrayOf(1) + max) + codeSection(byteArrayOf()),
            section(13, byteArrayOf(1, 0) + max),
        )) {
            val failure = assertFailsWith<InvalidModule> { Module.decode(WASM_HEADER + declaration) }
            assertTrue(failure.message.orEmpty().contains("type index 4294967295"), failure.message)
        }
    }

    @Test
    fun fullWidthOperandsAreValidatedOnlyAfterDecodingTheEntireModule() {
        for (index in listOf(0x8000_0000u, UInt.MAX_VALUE)) {
            val encoded = u32(index) // also the positive s33 encoding of these two indices
            for (op in listOf(
                byteArrayOf(0x10), byteArrayOf(0x20), byteArrayOf(0x0c), byteArrayOf(0x23),
                byteArrayOf(0x25), byteArrayOf(0x3f), byteArrayOf(0x08), byteArrayOf(0xd0.toByte()),
                byteArrayOf(0xfb.toByte(), 0x01), byteArrayOf(0xfc.toByte(), 13),
            )) {
                val body = op + encoded
                assertFailsWith<InvalidModule> { Module.decode(moduleWithFunction(body)) }
                assertFailsWith<WasmDecodeException> {
                    Module.decode(moduleWithFunction(body + byteArrayOf(0xff.toByte())))
                }
            }
            val block = byteArrayOf(0x02) + encoded + byteArrayOf(0x0b)
            assertFailsWith<InvalidModule> { Module.decode(moduleWithFunction(block)) }
            assertFailsWith<WasmDecodeException> { Module.decode(moduleWithFunction(block + byteArrayOf(-1))) }
            for (section in listOf(
                section(7, byteArrayOf(1, 0, 0) + encoded),
                section(8, encoded),
                section(9, byteArrayOf(1, 2) + encoded + byteArrayOf(0x41, 0, 0x0b, 0, 0)),
                section(11, byteArrayOf(1, 2) + encoded + byteArrayOf(0x41, 0, 0x0b, 0)),
            )) {
                assertFailsWith<InvalidModule> { Module.decode(WASM_HEADER + section) }
                assertFailsWith<WasmDecodeException> { Module.decode(WASM_HEADER + section + byteArrayOf(14, 0)) }
            }
        }
    }

    @Test
    fun fullWidthFixedArrayCountsConsumeOnlyConcreteOperandsInUnreachableCode() {
        val declarations = WASM_HEADER + section(1, byteArrayOf(2, 0x5e, 0x7f, 0, 0x60, 0, 0)) +
            section(3, byteArrayOf(1, 1))
        for (count in listOf(0x8000_0000u, UInt.MAX_VALUE)) {
            val body = byteArrayOf(0xfb.toByte(), 8, 0) + u32(count) + byteArrayOf(0x1a)
            val valid = Module.decode(declarations + codeSection(byteArrayOf(0, 0x41, 0) + body))
            assertEquals(count, assertIs<io.heapy.kwasm.binary.Instr.ArrayNewFixed>(
                valid.functions.single().body[2],
            ).count)
            assertFailsWith<InvalidModule> { Module.decode(declarations + codeSection(body)) }
            assertFailsWith<InvalidModule> {
                Module.decode(declarations + codeSection(byteArrayOf(0, 0x42, 0) + body))
            }
        }
    }

    private fun wasm(unknownSection: Boolean = false): ByteArray =
        if (unknownSection) WASM_HEADER + byteArrayOf(14, 0) else WASM_HEADER.copyOf()

    private fun moduleWithFunction(body: ByteArray): ByteArray =
        WASM_HEADER +
            section(1, byteArrayOf(1, 0x60, 0, 0)) +
            section(3, byteArrayOf(1, 0)) +
            codeSection(body)

    private fun codeSection(instructions: ByteArray): ByteArray {
        val functionBody = byteArrayOf(0) + instructions + byteArrayOf(0x0B)
        return section(10, byteArrayOf(1) + u32(functionBody.size.toUInt()) + functionBody)
    }

    private fun section(id: Int, payload: ByteArray): ByteArray =
        byteArrayOf(id.toByte()) + u32(payload.size.toUInt()) + payload

    private fun u32(value: UInt): ByteArray {
        var remaining = value
        val bytes = mutableListOf<Byte>()
        do {
            var byte = (remaining and 0x7Fu).toInt()
            remaining = remaining shr 7
            if (remaining != 0u) byte = byte or 0x80
            bytes += byte.toByte()
        } while (remaining != 0u)
        return bytes.toByteArray()
    }

    private fun u64(value: ULong): ByteArray {
        var remaining = value
        val bytes = mutableListOf<Byte>()
        do {
            var byte = (remaining and 0x7FuL).toInt()
            remaining = remaining shr 7
            if (remaining != 0uL) byte = byte or 0x80
            bytes += byte.toByte()
        } while (remaining != 0uL)
        return bytes.toByteArray()
    }

    private companion object {
        val WASM_HEADER: ByteArray =
            byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
    }
}

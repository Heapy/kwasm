package io.heapy.kwasm.tck

import io.heapy.kwasm.binary.ByteReader
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleDecoder
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.wat.WatComposer

internal val specLimits: ModuleValidationLimits = ModuleValidationLimits()

internal fun TckAssetLoader.decodeSpecModule(filename: String, text: Boolean, features: ModuleFeatures): Module {
    val asset = load(filename)
    val bytes = if (text) WatComposer.compose(asset.decodeToString(throwOnInvalidSequence = true)) else asset
    return ModuleDecoder(ByteReader(bytes), specLimits, features).decodeWithTableLimit(ULong.MAX_VALUE)
}

internal fun WastScript.commandsInSourceOrder(): List<WastCommand> {
    fun inOrder(commands: List<WastCommand>): List<WastCommand> = commands.flatMap {
        if (it is WastCommand.Thread) inOrder(it.commands) else listOf(it)
    }
    return inOrder(commands)
}

/** Never lower negative validation or malformed operands. Link and start failures have valid code. */
internal fun WastScript.compilerInputs(features: ModuleFeatures, assets: TckAssetLoader): Sequence<Module> =
    forProfile(features, assets).commandsInSourceOrder().asSequence().mapNotNull { command ->
        val filename = when (command) {
            is WastCommand.Module -> command.filename
            is WastCommand.ModuleDefinition -> command.filename
            is WastCommand.AssertUnlinkable -> command.filename
            is WastCommand.AssertUninstantiable -> command.filename
            else -> return@mapNotNull null
        }
        val text = command is WastCommand.Module && command.moduleType == "text"
        assets.decodeSpecModule(filename, text, features)
    }

internal fun corpusFeatures(proposal: String?): ModuleFeatures = when (proposal) {
    null -> ModuleFeatures()
    "multibyte-array-access" -> ModuleFeatures(multibyteArrayAccess = true)
    "rounding-mode-control" -> ModuleFeatures(roundingVariants = true)
    "relaxed-dead-code-validation" -> ModuleFeatures(relaxedDeadCodeValidation = true)
    "threads" -> ModuleFeatures(threads = true)
    "acquire-release-atomics" -> ModuleFeatures(threads = true, acquireReleaseAtomics = true)
    "custom-descriptors" -> ModuleFeatures(customDescriptors = true)
    "stack-switching" -> ModuleFeatures(stackSwitching = true)
    "custom-page-sizes" -> ModuleFeatures(customPageSizes = true)
    "compact-import-section" -> ModuleFeatures(compactImports = true)
    "wide-arithmetic" -> ModuleFeatures(wideArithmetic = true)
    else -> error("Unknown TCK proposal '$proposal'")
}

// The proposal's pinned pre-reference-types script still says assert_invalid
// for every case. Check the Core 3.0 expectation against exactly the same bytes
// before applying the syntactic frame rules from Push-Pop.md.
internal fun WastScript.forProfile(features: ModuleFeatures, assets: TckAssetLoader): WastScript {
    if (!features.relaxedDeadCodeValidation || !sourceFilename.endsWith("unreached-invalid.wast")) return this
    check(commands.size == 111 && commands.all { it is WastCommand.AssertInvalid })
    return copy(commands = commands.mapIndexed { index, command ->
        val invalid = command as WastCommand.AssertInvalid
        val bytes = assets.load(invalid.filename)
        val case = index + 1
        if (case == 88) { // br_table pops bottom at two equal-arity, differently typed labels.
            Module.decode(bytes)
        } else {
            try {
                Module.decode(bytes)
                error("Unexpectedly valid in Core 3.0 at line ${invalid.line}")
            } catch (_: InvalidModule) {
                // Required by the baseline profile.
            }
        }
        // In case 82 the inner block has no result. Its reachable parent still needs i32.
        when (case) {
            in 5..13, 15, in 17..23, 25, in 27..33, 37, in 39..45, in 79..81, in 83..86, 88, in 109..111 ->
                WastCommand.Module(invalid.line, invalid.filename)
            else -> invalid
        }
    })
}

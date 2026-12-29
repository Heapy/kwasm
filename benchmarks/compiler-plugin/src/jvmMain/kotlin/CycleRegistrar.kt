@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package io.heapy.kwasm.plugin

import java.io.File
import java.net.URLClassLoader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.function.Function
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.symbols.IrFunctionSymbol
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

public class CycleRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String = "io.heapy.kwasm.cycles"
    override val supportsK2: Boolean = true

    @OptIn(org.jetbrains.kotlin.config.MessageCollectorAccess::class)
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        IrGenerationExtension.registerExtension(Cycles(configuration.getNotNull(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY)))
    }
}

private class Graph : IrVisitorVoid() {
    private val indices = mutableMapOf<IrFunctionSymbol, Int>()
    private val edges = mutableListOf<MutableSet<IrFunctionSymbol>>()
    private var current: MutableSet<IrFunctionSymbol>? = null
    val names = mutableListOf<String>()

    override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

    override fun visitFunction(declaration: IrFunction) {
        val enclosing = current
        current = if (declaration.body == null) null else {
            check(indices.put(declaration.symbol, names.size) == null)
            names.add(declaration.name.asString())
            linkedSetOf<IrFunctionSymbol>().also { edges.add(it) }
        }
        declaration.acceptChildrenVoid(this)
        current = enclosing
    }

    override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
        current?.add(expression.symbol)
        expression.acceptChildrenVoid(this)
    }

    // Only statically named calls to bodies owned by this compilation.
    fun encode(): ByteArray {
        val lists = edges.map { calls -> calls.mapNotNull { indices[it] }.sorted() }
        var offset = lists.size + 2
        val bytes = ByteBuffer.allocate((offset + lists.sumOf { it.size }) * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(lists.size)
        bytes.putInt(offset)
        for (calls in lists) {
            offset += calls.size
            bytes.putInt(offset)
        }
        for (calls in lists) for (callee in calls) bytes.putInt(callee)
        return bytes.array()
    }
}

private class Cycles(private val messages: MessageCollector) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val start = System.nanoTime()
        val graph = Graph()
        moduleFragment.acceptChildrenVoid(graph)
        val bytes = graph.encode()
        val ready = System.nanoTime()
        var loaded = ready
        var decoded = ready
        var analyzed = ready
        val reply = System.getenv("KWASM_PLUGIN_MODULE")?.let { path ->
            // The Kotlin/Native compiler bundles an incompatible coroutines runtime.
            // Cross this boundary with JDK classes and primitive arrays only.
            val location = CycleRegistrar::class.java.protectionDomain.codeSource.location
            val host = File(location.toURI()).resolveSibling("kwasm-host.jar")
            URLClassLoader(arrayOf(host.toURI().toURL()), ClassLoader.getPlatformClassLoader()).use { loader ->
                val type = loader.loadClass("io.heapy.kwasm.plugin.host.Analysis")
                val constructor = type.getConstructor(ByteArray::class.java)
                val wasm = File(path).readBytes()
                loaded = System.nanoTime()
                @Suppress("UNCHECKED_CAST")
                val runner = constructor.newInstance(wasm) as Function<ByteArray, ByteArray>
                decoded = System.nanoTime()
                runner.apply(bytes).also { analyzed = System.nanoTime() }
            }
        }
        val names = graph.names
        if (reply != null) {
            check(reply.size == names.size * 4)
            val labels = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            val cycles = names.indices.filter { labels[it] >= 0 }.groupBy { labels[it] }
            val examples = cycles.values.sortedByDescending { it.size }.take(3).joinToString { group ->
                group.take(3).joinToString(" / ") { names[it] }
            }
            val detail = if (examples.isEmpty()) "" else ", including $examples"
            messages.report(CompilerMessageSeverity.INFO, "kwasm found ${cycles.size} recursive groups in " +
                "${names.size} local functions$detail")
        }
        val end = System.nanoTime()
        println("CYCLES nodes=${names.size} edges=${bytes.size / 4 - names.size - 2} " +
            "extractNs=${ready - start} loadNs=${loaded - ready} decodeNs=${decoded - loaded} analyzeNs=${analyzed - decoded} " +
            "reportNs=${end - analyzed} hash=${bytes.contentHashCode()} result=${reply?.contentHashCode() ?: 0}")
        System.getenv("KWASM_PLUGIN_CAPTURE")?.let {
            val root = File(it).also { directory -> directory.mkdirs() }
            root.resolve("graph.bin").writeBytes(bytes)
            root.resolve("names.txt").writeText(names.joinToString("\n"))
            if (reply != null) root.resolve("labels.bin").writeBytes(reply)
        }
    }
}

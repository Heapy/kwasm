package io.heapy.kwasm.tck

/** A manifest declares which entry to exercise even when the binary exports several command worlds. */
internal class ComponentCase(
    val name: String,
    val entry: String,
    val imports: Set<String>,
    val digest: String?,
    val upstream: Boolean,
    val world: String,
    val arguments: List<String>,
    val environment: Map<String, String>,
    val root: String?,
    val mount: String,
    val exitCode: Int,
    val operations: List<Operation>,
)

internal sealed interface Operation {
    class Write(val data: String) : Operation
    class Read(val stream: String, val data: String) : Operation
    class Connect(val id: String) : Operation
    class Send(val id: String, val data: String) : Operation
    class Receive(val id: String, val data: String) : Operation
    class Request(
        val method: String, val path: String, val headers: Map<String, String>, val body: String,
        val status: Int, val expectedHeaders: Map<String, String>, val expectedBody: String?,
    ) : Operation
    data object Kill : Operation
}

internal fun componentCases(json: String, minor: Int): List<ComponentCase> {
    val rows = (Json.parse(json) as? JsonValue.Array)?.values ?: error("expected WASI component manifest array")
    require(rows.isNotEmpty()) { "empty WASI component manifest" }
    val names = mutableSetOf<String>()
    return rows.map { value ->
        val row = value.asObject("component")
        row.requireOnlyKeys(setOf("name", "entry", "imports", "expect", "sha256", "generatedSha256"))
        val name = row.expectString("name")
        require(name.matches(Regex("[a-z0-9-]+[.]wasm")) && names.add(name)) { "invalid or duplicate component '$name'" }
        val imports = requireNotNull(row.stringArray("imports"))
        require(imports.distinct().size == imports.size)
        val upstream = row.optionalString("sha256")
        val generated = row.optionalString("generatedSha256")
        require(upstream == null || generated == null) { "multiple component origins" }
        val digest = upstream ?: generated
        require(digest != null || imports.none { it.startsWith("wasi:sockets/") }) { "unverified socket fixture" }
        require(digest == null || digest.matches(Regex("[a-f0-9]{64}")))
        val entry = row.expectString("entry")
        val spec = requireNotNull(row["expect"]).asObject("expect")
        val world = spec.optionalString("world") ?: "wasi:cli/command"
        val api = when (world) {
            "wasi:cli/command" -> "wasi:cli/run"
            "wasi:http/proxy" -> "wasi:http/incoming-handler"
            "wasi:http/service", "wasi:http/middleware" -> "wasi:http/handler"
            else -> error("unknown WASI world '$world'")
        }
        require(entry.startsWith("$api@0.$minor.") && entry.substringAfterLast('.').toUIntOrNull() != null) {
            "entry $entry does not implement $world 0.$minor"
        }
        val service = api.startsWith("wasi:http/")
        val steps = spec.optionalArray("operations")
        val run: JsonValue.Object
        val wait: JsonValue.Object
        val actions = mutableListOf<Operation>()
        if (steps == null) {
            require(!service)
            spec.requireOnlyKeys(setOf("world", "root", "mount", "args", "env", "stdout", "stderr", "exit_code"))
            run = spec
            wait = spec
            for (id in listOf("stdout", "stderr")) spec.optionalString(id)?.let { actions.add(Operation.Read(id, it)) }
        } else {
            spec.requireOnlyKeys(setOf("world", "proposals", "operations"))
            val proposals = spec.stringArray("proposals").orEmpty()
            require(proposals.all { it == "http" || it == "sockets" }) { "unsupported proposals $proposals" }
            require(steps.size >= 2)
            run = steps.first().asObject("run")
            wait = steps.last().asObject("wait")
            run.requireOnlyKeys(setOf("type", "root", "args", "env"))
            wait.requireOnlyKeys(setOf("type", "exit_code"))
            require(run.expectString("type") == "run" && wait.expectString("type") == "wait")
            val connections = mutableSetOf<String>()
            for (i in 1 until steps.lastIndex) {
                val op = steps[i].asObject("operations[$i]")
                val type = op.expectString("type")
                require(service == (type == "request" || type == "kill")) { "$type not available in $world" }
                val action = when (type) {
                    "write", "read", "send", "recv" -> {
                        op.requireOnlyKeys(setOf("type", "id", "payload"))
                        val id = op.expectString("id")
                        val data = op.expectString("payload")
                        when (type) {
                            "write" -> Operation.Write(data).also { require(id == "stdin") }
                            "read" -> Operation.Read(id, data).also { require(id == "stdout" || id == "stderr") }
                            "send" -> Operation.Send(id, data).also { require(id in connections) }
                            else -> Operation.Receive(id, data).also { require(id in connections) }
                        }
                    }
                    "connect" -> {
                        op.requireOnlyKeys(setOf("type", "id", "protocol_type"))
                        require("sockets" in proposals && op.expectString("protocol_type") == "tcp")
                        Operation.Connect(op.expectString("id")).also { require(connections.add(it.id)) }
                    }
                    "request" -> {
                        op.requireOnlyKeys(setOf("type", "method", "path", "headers", "body", "response"))
                        val response = requireNotNull(op["response"]).asObject("response")
                        response.requireOnlyKeys(setOf("status", "headers", "body"))
                        Operation.Request(
                            op.expectString("method"), op.expectString("path"), op.stringMap("headers").orEmpty(),
                            op.optionalString("body").orEmpty(), requireNotNull(response.uint("status")).toInt().also {
                                require(it in 100..599)
                            }, response.stringMap("headers").orEmpty(), response.optionalString("body"),
                        )
                    }
                    "kill" -> {
                        op.requireOnlyKeys(setOf("type", "signal"))
                        require(op.expectString("signal") == "SIGINT" && i == steps.lastIndex - 1)
                        Operation.Kill
                    }
                    else -> error("unsupported component operation '$type'")
                }
                actions.add(action)
            }
            if (service) require(actions.lastOrNull() == Operation.Kill && actions.any { it is Operation.Request })
        }
        val root = run.optionalString("root")
        if (root != null) validateImagePath(root, "root")
        val mount = run.optionalString("mount")
        require(mount == null || root != null && (mount == "/" || mount == "."))
        ComponentCase(
            name, entry, imports.toSet(), digest, upstream != null, world, run.stringArray("args").orEmpty(),
            run.stringMap("env").orEmpty(), root, mount ?: ".", (wait.uint("exit_code") ?: 0u).toInt(), actions,
        )
    }
}

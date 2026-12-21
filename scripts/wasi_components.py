"""Reproduce the WASI component contracts, using wasm-tools only at build time."""
import argparse
import base64
import hashlib
import io
import json
import re
from pathlib import Path
import subprocess
import tarfile
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / "wasm-tck/components"
PINS = json.loads((FIXTURES / "inputs.json").read_text())
ADAPTER = "wasi_snapshot_preview1.command.wasm"
GUEST = ROOT / ("samples/wasi-cli/build/compileSync/wasmWasi/main/productionExecutable"
                "/kotlin/kwasm-samples-wasi-cli.wasm")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def artifact(url, dest, expected):
    if dest.exists():
        data = dest.read_bytes()
    else:
        with urllib.request.urlopen(url, timeout=90) as response:
            data = response.read()
    if sha(data) != expected:
        raise ValueError(f"{dest}: unexpected SHA-256 {sha(data)}")
    if not dest.exists():
        dest.write_bytes(data)
    return data


def release(project, version, name):
    return f"https://github.com/{PINS[project]['repository']}/releases/download/v{version}/{name}"


def wit(tool, source):
    return json.loads(subprocess.check_output([tool, "component", "wit", source, "--json"]))


def item_name(package, name):
    module, version = package.split("@")
    return f"{module}/{name}@{version}"


class Surface:
    """Strip docs, numeric IDs and resolver order, retaining the ABI and resource owners."""

    def __init__(self, doc):
        self.doc = doc
        self.names = {
            index: item_name(package["name"], name)
            for package in doc["packages"]
            for name, index in package["interfaces"].items()
        }
        self.memo = {}

    def shape(self, index):
        if index is None:
            return "_"
        if isinstance(index, str):
            return index
        if index in self.memo:
            return self.memo[index]
        value = self.doc["types"][index]
        kind = value["kind"]
        if kind == "resource":
            result = self.names[value["owner"]["interface"]] + "#" + value["name"]
        elif "type" in kind:
            result = self.shape(kind["type"])
        else:
            (tag, body), = kind.items()
            if tag in ("option", "list", "future", "stream"):
                members = [self.shape(body)]
            elif tag == "handle":
                (tag, resource), = body.items()
                members = [self.shape(resource)]
            elif tag == "tuple":
                members = [self.shape(v) for v in body["types"]]
            elif tag == "result":
                members = [self.shape(body[k]) for k in ("ok", "err")]
            elif tag in ("record", "variant"):
                members = [v["name"] + ":" + self.shape(v["type"]) for v in
                           body["fields" if tag == "record" else "cases"]]
            elif tag in ("enum", "flags"):
                members = [v["name"] for v in body["flags" if tag == "flags" else "cases"]]
            else:
                raise ValueError(f"unhandled WIT type {kind}")
            result = tag + "(" + ",".join(members) + ")"
        self.memo[index] = result
        return result

    def functions(self, index):
        for name, f in self.doc["interfaces"][index]["functions"].items():
            kind = f["kind"]
            asynchronous = (kind if isinstance(kind, str) else next(iter(kind))).startswith("async-")
            args = [(arg["name"], self.shape(arg["type"])) for arg in f["params"]]
            yield name, asynchronous, args, self.shape(f.get("result"))

    def interface(self, index):
        iface = self.doc["interfaces"][index]
        prefix = self.names[index]
        yield "interface " + prefix
        for name, obj in iface["types"].items():
            yield f"type {prefix}#{name} {self.shape(obj)}"
        for name, asynchronous, args, result in self.functions(index):
            params = ",".join(k + ":" + t for k, t in args)
            yield f"func {prefix}#{name} {'async ' if asynchronous else ''}({params})->{result}"

    def interfaces(self, world, field):
        return [v["interface"]["id"] for v in world[field].values()]

    def package(self, name):
        package, = [pkg for pkg in self.doc["packages"] if pkg["name"] == name]
        for index in package["interfaces"].values():
            yield from self.interface(index)
        for label, wid in package["worlds"].items():
            world = self.doc["worlds"][wid]
            fields = [
                direction + "=" + ",".join(sorted(self.names[i] for i in self.interfaces(world, direction)))
                for direction in ("imports", "exports")
            ]
            yield f"world {item_name(name, label)} " + " ".join(fields)


def link_probes(tool, package, surface, name, directory):
    # Templates exercise import and export validation only. Never count them as guest executions.
    directory.mkdir(parents=True, exist_ok=True)
    spec, = [pkg for pkg in surface.doc["packages"] if pkg["name"] == name]
    for world in spec["worlds"]:
        for abi in ("sync", "callback"):
            core = directory.parent.parent / "template.core.wasm"
            target = directory / f"{package.name}-{world}-{abi}.wasm"
            options = ["--async-callback"] if abi == "callback" else []
            subprocess.run([tool, "component", "embed", package, "--world", world, "--dummy-names", "legacy",
                            *options, "-o", core], check=True)
            subprocess.run([tool, "component", "new", core, "-o", target], check=True)
            subprocess.run([tool, "validate", "-f", "cm-async", target], check=True)


def read_packages(tool, cache, probes=None):
    for version, digest in PINS["wit"]["releases"].items():
        folder = "wasi-wit-" + version
        name = folder + ".tar.gz"
        archive = artifact(release("wit", version, name), cache / name, digest)
        with tempfile.TemporaryDirectory() as tmp:
            with tarfile.open(fileobj=io.BytesIO(archive)) as bundle:
                for entry in bundle:
                    if not entry.isfile():
                        continue
                    parts = Path(entry.name).parts
                    if parts[0] != folder or ".." in parts or not entry.name.endswith(".wit"):
                        raise ValueError(entry.name)
                    target = Path(tmp) / entry.name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(bundle.extractfile(entry).read())
            for package in sorted((Path(tmp) / folder).iterdir()):
                if version == "0.3.3" and package.name == "http":
                    middleware(tool, package, cache)
                name = f"wasi:{package.name}@{version}"
                surface = Surface(wit(tool, package))
                if version == "0.3.3" and probes is not None:
                    link_probes(tool, package, surface, name, probes)
                yield name, surface


def middleware(tool, package, cache):
    core = cache / "middleware.core.wasm"
    target = cache / "middleware.wasm"
    subprocess.run([tool, "component", "embed", package, "-w", "middleware",
                    FIXTURES / "worlds/middleware.wat", "-o", core], check=True)
    subprocess.run([tool, "component", "new", core, "-o", target], check=True)
    subprocess.run([tool, "validate", target], check=True)


def proxy_source(name, cache, directory):
    pin = PINS[name]
    url = f"https://codeload.github.com/{pin['repository']}/legacy.tar.gz/{pin['commit']}"
    data = artifact(url, cache / f"{name}.tar.gz", pin["sha256"])
    source = directory / name
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        for entry in archive:
            if not entry.isfile():
                continue
            path = Path(entry.name)
            if path.is_absolute() or ".." in path.parts or len(path.parts) < 2:
                raise ValueError(f"unexpected archive path: {path}")
            target = source.joinpath(*path.parts[1:])
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.extractfile(entry).read())
    return source


def kotlin_proxy(tool, cache):
    # The sample Makefile uses a moving branch. Select the matching generator
    # revision, build only its Kotlin backend, and verify the resulting guest.
    pin = PINS["kotlin-proxy"]
    target = cache / "kotlin-proxy.wasm"
    if target.exists() and sha(target.read_bytes()) == pin["component"]:
        return target
    with tempfile.TemporaryDirectory(dir=cache) as tmp:
        sample = proxy_source("kotlin-proxy", cache, Path(tmp))
        generator = proxy_source("wit-bindgen", cache, Path(tmp))
        reactor = sample / "wasi_snapshot_preview1.reactor.wasm"
        if sha(reactor.read_bytes()) != pin["reactor"]:
            raise ValueError("unexpected reactor adapter")
        build = cache / "bindgen-target"
        subprocess.run(["cargo", "build", "--locked", "--no-default-features", "--features", "kotlin",
                        "--bin", "wit-bindgen", "--target-dir", build], cwd=generator, check=True)
        subprocess.run([build / "debug/wit-bindgen", "kotlin", "--kotlin-imports", "impl.*",
                        "--generate-cabi-realloc-export=false", "wit", "--out-dir=src/wasmWasiMain/kotlin/bindings"],
                       cwd=sample, check=True)
        subprocess.run([ROOT / "gradlew", "-p", sample, "-Pkotlin.compiler.execution.strategy=in-process",
                        "compileDevelopmentExecutableKotlinWasmWasi"], check=True)
        wasm = sample / "build/compileSync/wasmWasi/main/developmentExecutable/kotlin/sample-wasi-http-kotlin.wasm"
        embedded = sample / "build/embedded.wasm"
        subprocess.run([tool, "component", "embed", sample / "wit", wasm, "-o", embedded], check=True)
        subprocess.run([tool, "component", "new", embedded, "--adapt", f"wasi_snapshot_preview1={reactor}",
                        "-o", target], check=True)
        subprocess.run([tool, "validate", target], check=True)
    digest = sha(target.read_bytes())
    if digest != pin["component"]:
        raise ValueError(f"unexpected Kotlin proxy SHA-256 {digest}")
    return target


def output(path, body, update):
    if update:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, encoding="utf-8")
    elif not path.exists() or path.read_text(encoding="utf-8") != body:
        raise ValueError(f"contract changed: {path}. Inspect the inputs before --update")


def signatures(tool, cache, update, probes=None):
    packages = dict(read_packages(tool, cache, probes))
    rows = {line for pkg, surface in packages.items() for line in surface.package(pkg)}
    if len(packages) != 13 or any("clocks/timezone@0.3." in r or "http/filter" in r for r in rows):
        raise ValueError("unexpected set of stable packages")
    output(FIXTURES / "stable.wit.txt", "\n".join(sorted(rows)) + "\n", update)
    for version in PINS["wit"]["releases"]:
        lines = [r for r in rows if "@" + version in r]
        print(version, {k: sum(line.startswith(k + " ") for line in lines)
                        for k in ("world", "interface", "func", "type")})
    if probes is not None:
        worlds = sorted(r for r in rows if r.startswith("world ") and "@0.3.3 " in r)
        if len(worlds) != 8:
            raise ValueError(f"unexpected stable WASI 0.3 world set {worlds}")
        (probes / "manifest.txt").write_text("\n".join(worlds) + "\n")
    return packages


def case(tool, source, target, metadata, contracts):
    surface = Surface(wit(tool, source))
    world, = surface.doc["worlds"]
    imports = surface.interfaces(world, "imports")
    exports = surface.interfaces(world, "exports")
    for idx in imports + exports:
        contracts.update(surface.interface(idx))
    matches = [surface.names[i] for i in exports if surface.names[i].startswith(target)]
    if len(matches) != 1:
        raise ValueError(f"{source}: expected exactly one {target} entry, saw {matches}")
    return dict(name=source.name, entry=matches[0],
                imports=sorted(surface.names[i] for i in imports), expect=metadata)



TYPES = {
    "_": "Unit", "u8": "Int", "u16": "Int", "u32": "Int", "s8": "Int", "s16": "Int",
    "s32": "Int", "u64": "Long", "s64": "Long", "bool": "Boolean", "string": "String",
    "f32": "Float", "f64": "Double", "char": "Int", "enum": "String", "flags": "Set<String>",
    "result": "ComponentVariant", "option": "ComponentVariant", "variant": "ComponentVariant",
    "record": "ComponentRecord", "own": "ComponentResource", "borrow": "ComponentResource",
    "tuple": "List<Any?>", "stream": "ComponentStream", "future": "ComponentFuture",
}


def kotlin_type(shape):
    if shape == "list(u8)":
        return "ByteArray"
    if shape.startswith("list("):
        return "List<" + kotlin_type(shape[5:-1]) + ">"
    return TYPES[shape.split("(")[0]]


def camel(label):
    return "".join(fragment.capitalize() for fragment in re.findall("[a-z0-9]+", label))


def kotlin_bindings(packages, minor):
    lines = ["// Generated by scripts/wasi_components.py from pinned WIT. Do not edit.",
             '@file:Suppress("UNCHECKED_CAST", "unused")', "",
             "package io.heapy.kwasm.wasi.components", "",
             "import io.heapy.kwasm.component.*", ""]
    types = []
    for package, surface in sorted(packages.items()):
        if f"@0.{minor}." not in package or package.startswith("wasi:sockets@0.2."):
            continue
        description, = [pkg for pkg in surface.doc["packages"] if pkg["name"] == package]
        for iface, i in sorted(description["interfaces"].items()):
            name = surface.names[i]
            klass = "P" + minor + camel(name[5:].split("@")[0])
            for label, obj in sorted(surface.doc["interfaces"][i]["types"].items()):
                types.append(f'    type("{name}", "{label}", "{surface.shape(obj)}")')
            functions = sorted(surface.functions(i))
            if not functions:
                continue
            lines.append(f'internal class {klass}(bindings: WasiBindings) : InterfaceBindings(bindings, "{name}") {{')
            for label, asynchronous, args, result in functions:
                kotlin = camel(label.replace("[method]", "").replace("[static]", ""))
                method = kotlin[0].lower() + kotlin[1:]
                params = ", ".join(kotlin_type(t) for _, t in args)
                invoke = ", ".join(f"args[{j}] as {kotlin_type(t)}" for j, (_, t) in enumerate(args))
                signature = ("async " if asynchronous else "") + "(" + ",".join(k+":"+t for k, t in args) + ")->" + result
                lines.append(f'    fun {method}(call: suspend ({params}) -> {kotlin_type(result)}) =')
                lines.append(f'        bind("{label}", "{signature}") {{' + (" args ->" if args else ""))
                lines.append(f'            call({invoke})')
                lines.append('        }')
            lines.extend(["}", ""])
    lines.extend([f"internal fun WasiBindings.p{minor}Types() {{", *types, "}", ""])
    return "\n".join(lines)


def validate_compatibility(contracts, stable):
    def line(s):
        return re.sub(r"@0\.(\d+)\.\d+", r"@0.\1", s)
    supported = {line(r) for r in stable if r.startswith("func ")}
    required = {line(r) for r in contracts if r.startswith("func ")}
    if not required or not required <= supported:
        raise ValueError(f"unmatched component signatures: {sorted(required - supported)[:2]}")


def fixtures(tool, cache, testsuite, update):
    command = PINS["wasmtime"]
    adapter = cache / ADAPTER
    artifact(release("wasmtime", command["version"], ADAPTER), adapter, command[ADAPTER])
    for path in sorted(FIXTURES.glob("*.wat")):
        dest = cache / path.with_suffix(".wasm").name
        subprocess.run([tool, "parse", path, "-o", dest], check=True)
        subprocess.run([tool, "validate", "-f", "cm-async,cm-map,cm-implements,cm-threading", dest], check=True)
    kotlin = cache / "sum-p2.wasm"
    subprocess.run([tool, "component", "new", GUEST, "--adapt", f"wasi_snapshot_preview1={adapter}",
                    "-o", kotlin], check=True)
    subprocess.run([tool, "validate", kotlin], check=True)
    contracts = set()
    simple = {"exit_code": 0, "stdout": "", "stderr": ""}
    p2 = [
        case(tool, kotlin, "wasi:cli/run@0.2.", dict(simple, args=["10", "-3", "35"],
                                                      stdout="sum = 42\n"), contracts),
        case(tool, cache / "sync-p2.wasm", "wasi:cli/run@0.2.", simple, contracts),
    ]
    proxy = {"world": "wasi:http/proxy", "operations": [
        {"type": "run"},
        {"type": "request", "method": "POST", "path": "/echo", "body": "hello, echo",
         "response": {"status": 200, "body": "hello, echo"}},
        {"type": "request", "method": "GET", "path": "/echo-headers", "headers": {"x-echo": "ping"},
         "response": {"status": 200, "headers": {"x-echo": "ping"}}},
        {"type": "kill", "signal": "SIGINT"}, {"type": "wait"}]}
    p2.append(case(tool, kotlin_proxy(tool, cache), "wasi:http/incoming-handler@0.2.9", proxy, contracts))
    p3 = [case(tool, cache / "async-p3.wasm", "wasi:cli/run@0.3.", simple, contracts)]
    folder = testsuite / PINS["testsuite"]["path"]
    for path in sorted(folder.glob("*.wasm")):
        spec = path.with_suffix(".json")
        meta = json.loads(spec.read_text()) if spec.exists() else {}
        if path.name == "cli-stdio.wasm" and not meta:
            # The Rust guest drops both writable ends after writing one NUL to each stream.
            meta = dict(simple, stdout="\0", stderr="\0")
        entry = "wasi:http/handler@" if meta.get("world") == "wasi:http/service" else "wasi:cli/run@"
        row = case(tool, path, entry + "0.3.", meta, contracts)
        row["sha256"] = sha(path.read_bytes())
        p3.append(row)
    if len(p3) != 45 or sum(x["entry"].startswith("wasi:http/") for x in p3) != 3:
        raise ValueError("expected 41 CLI and 3 HTTP components from the pinned suite")
    forward = {"world": "wasi:http/middleware", "operations": [
        {"type": "run"},
        {"type": "request", "method": "GET", "path": "/", "response": {"status": 200, "body": "next"}},
        {"type": "request", "method": "POST", "path": "/", "body": "message",
         "response": {"status": 201, "body": "message"}},
        {"type": "kill", "signal": "SIGINT"}, {"type": "wait"}]}
    p3.append(case(tool, cache / "pure-p3.wasm", "wasi:cli/run@0.3.3", dict(simple, args=["x"]), contracts))
    p3.append(case(tool, cache / "middleware.wasm", "wasi:http/handler@0.3.3", forward, contracts))
    p3.append(case(tool, cache / "two-runs.wasm", "wasi:cli/run@0.3.3", dict(simple, exit_code=1), contracts))
    for name, cases in [("p2", p2), ("p3", p3)]:
        output(FIXTURES / f"{name}.json", json.dumps(cases, indent=2, sort_keys=True) + "\n", update)
    validate_compatibility(contracts, (FIXTURES / "stable.wit.txt").read_text().splitlines())
    output(FIXTURES / "guests.wit.txt", "\n".join(sorted(contracts)) + "\n", update)
    # A self-contained, read-only input directory for the JVM, Native and simulator runners.
    suite = cache / "suite"
    suite.mkdir(exist_ok=True)
    (suite / "sum-p1.wasm").write_bytes(GUEST.read_bytes())
    for name, cases in [("p2", p2), ("p3", p3)]:
        manifest = name + ".json"
        (suite / manifest).write_bytes((FIXTURES / manifest).read_bytes())
        for row in cases:
            source = (folder if "sha256" in row else cache) / row["name"]
            (suite / source.name).write_bytes(source.read_bytes())
    fs = folder / "fs-tests.dir"
    if sorted(x.name for x in fs.iterdir()) != ["a.txt", "b.txt"]:
        raise ValueError("unexpected upstream filesystem image")
    (suite / fs.name).mkdir(exist_ok=True)
    for file in fs.iterdir():
        if not file.is_file() or file.is_symlink():
            raise ValueError(f"invalid filesystem fixture {file}")
        (suite / fs.name / file.name).write_bytes(file.read_bytes())
    print(f"Verified {len(p2)} P2 and {len(p3)} P3 components, including all 44 upstream fixtures")


def binary_tests(tool, cache, update):
    paths = sorted((FIXTURES / "abi").glob("*.wat")) + sorted(FIXTURES.glob("*.wat"))
    target = ROOT / "wasm-component/src/commonTest/kotlin/io/heapy/kwasm/component/BinaryFixtures.kt"
    lines = ["// Generated by scripts/wasi_components.py from wasm-tck/components. Do not edit.",
             "package io.heapy.kwasm.component", "",
             "import kotlin.io.encoding.Base64", "",
             "internal fun fixture(name: String): ByteArray = Base64.decode(when (name) {"]
    for path in paths:
        binary = cache / path.with_suffix(".wasm").name
        subprocess.run([tool, "parse", path, "-o", binary], check=True)
        result = subprocess.run([tool, "validate", "-f", "cm-async,cm-map,cm-implements,cm-threading",
                                 binary], capture_output=True)
        if bool(result.returncode) != path.stem.endswith(".bad"):
            raise ValueError(f"{path.name}: unexpected reference validation {result.stderr!r}")
        data = base64.b64encode(binary.read_bytes()).decode()
        if path.stem == "portable-component":
            code = ("// Generated by scripts/wasi_components.py from portable-component.wat. Do not edit.\n"
                    "package io.heapy.kwasm.tck\n\n"
                    "import kotlin.io.encoding.Base64\n\n"
                    f'internal fun portableComponent(): ByteArray = Base64.decode("{data}")\n')
            output(ROOT / "wasm-tck/src/commonTest/kotlin/io/heapy/kwasm/tck/PortableComponent.kt", code, update)
            continue
        lines.append(f'    "{path.stem}" -> "{data}"')
    lines.extend(['    else -> error("unknown fixture $name")', "})", ""])
    output(target, "\n".join(lines), update)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool", default="wasm-tools")
    parser.add_argument("--cache", type=Path, default=ROOT / "build/wasi-components")
    parser.add_argument("--testsuite", type=Path)
    parser.add_argument("--update", action="store_true")
    args = parser.parse_args()
    version = subprocess.check_output([args.tool, "--version"], text=True).split()[1]
    if version != PINS["wasm-tools"]["version"]:
        raise ValueError(f"unverified wasm-tools {version}")
    args.cache = args.cache.resolve()
    args.cache.mkdir(parents=True, exist_ok=True)
    binary_tests(args.tool, args.cache, args.update)
    probes = args.cache / "suite/worlds" if args.testsuite is not None else None
    packages = signatures(args.tool, args.cache, args.update, probes)
    payload = base64.b64encode((args.cache / "middleware.wasm").read_bytes()).decode()
    test = ROOT / "wasm-wasi-components/src/commonTest/kotlin/io/heapy/kwasm/wasi/components"
    output(test / "HttpFixture.kt", "// Generated by scripts/wasi_components.py from worlds/middleware.wat.\n"
           "package io.heapy.kwasm.wasi.components\n\n"
           f'internal fun middlewareFixture() = kotlin.io.encoding.Base64.decode("{payload}")\n', args.update)
    dest = ROOT / "wasm-wasi-components/src/commonMain/kotlin/io/heapy/kwasm/wasi/components"
    for minor in ("2", "3"):
        output(dest / f"Preview{minor}Bindings.kt", kotlin_bindings(packages, minor), args.update)
    if args.testsuite is not None:
        fixtures(args.tool, args.cache, args.testsuite, args.update)


if __name__ == "__main__":
    main()

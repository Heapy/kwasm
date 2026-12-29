"""Pin and replay upstream proposal corpora independently of the Core 3.0 gate."""

import argparse
import csv
import hashlib
import json
from pathlib import Path
import re
import subprocess


# Revision and contents are both pinned. Keep the keys relative to test/core.
CORPORA = {
    "acquire-release-atomics": (
        "c232051c97a5fd463698fcfe82fb63ba6eed0eb0",
        {
            "acquire-release-atomics/basic.wast": (
                "168ba287ce41287f39bba422562aee7045e972cdfb5a9dab56ad418f7b316b0f", 309,
            ),
            "acquire-release-atomics/threaded.wast": (
                "661e43f24ca1a1f3bde53eb73fee8c55ed36cf3ecba46979bce13f11e3c43256", 44,
            ),
        },
    ),
    "rounding-mode-control": (
        "b07cb1c1f2d45991b6c8429d814790abad899245",
        {
            "rounding-variants.wast": (
                "619393c0016ca916e9c6ff37933bd1d3c91c3b60874d6ec9784a5a4198ffb7d0", 86,
            ),
        },
    ),
    "relaxed-dead-code-validation": (
        "829ad94dad4c98d94bc2bb6207739d11973ff373",
        {
            "unreached-invalid.wast": (
                "572b32f9ed9b29385b9150a68115946049d79c85d4b5ac494237d23cba0fac3f", 111,
            ),
        },
    ),
    "threads": (
        "cc535ada1aa21cfaa3cabf3ac73b89acef78a0a0",
        {
            "threads/LB.wast": (
                "4b31ae09d22c0226fa2085d0e9ccdcdde0222da7ff5187b617f56e15de3f9d56", 8,
            ),
            "threads/LB_atomic.wast": (
                "08783c82b7ed6cee74a3ed9c46c700ad3716f8af644fc30b7ae26bfb5f76b24a", 8,
            ),
            "threads/MP.wast": (
                "27276f290f3ae2881078b640828dccb02c76d50c4fa278cea9fd23960a4a51aa", 8,
            ),
            "threads/MP_atomic.wast": (
                "b06ae1c8d2f49f4b394b9bf0b2986d191a7c36b0d853b7936fbc5154c07b46a6", 8,
            ),
            "threads/SB.wast": (
                "9e9d301556bddd74d592359beeb68e13e187a034ecddc71be4a9747671499004", 8,
            ),
            "threads/SB_atomic.wast": (
                "767d6522639e79b6320e5458512defec309fee772da98904746e86f458cfee3a", 8,
            ),
            "threads/atomic.wast": (
                "8024e176949320bf8550d59434925e6c73e03485689dd00ba52603da695ca548", 372,
            ),
            "threads/deeply_nested.wast": (
                "3a82acbf0d88d5748b7f77554199d5d3e35c86e3d293d2120d9d7563c1aeaa2c", 6,
            ),
            "threads/nested.wast": (
                "be74f66b820853f56c8ca1a132e52c414c9b4567534511b7c10e3c8cedfbf038", 6,
            ),
            "threads/simple.wast": (
                "31097e5d258d078f3dfc9e5837b2aabd9ff12fb0944984cb91b51fa57152da76", 6,
            ),
            "threads/thread.wast": (
                "e3eac6d5d611a37aee1bcad377720fa1fecdf9100ed23e2c19a6faa0547092b5", 11,
            ),
            "threads/unlinkable.wast": (
                "1b39ca4a02f193f50e9ae6255de3caa3e113b387d25d72020dc02719fc3580d2", 5,
            ),
            "threads/wait_notify.wast": (
                "7f9b370a115d763ba6b5562111cd148f8a58c1821fbbbef895447b59276d7ad6", 5,
            ),
        },
    ),
    "custom-descriptors": (
        "99291ab1628bac3eace36e086744b5ec0c9ebedf",
        {
            "custom-descriptors/array_new_exact.wast": (
                "a496f395fe8e973f7078d2dfa0aa4d718595a22f355e9ea271f53651413c4e13", 1,
            ),
            "custom-descriptors/binary-descriptors.wast": (
                "7618009be4597e821461f064ba66ff1cb36dc8a731007e846a4eac0b60ed1fa0", 5,
            ),
            "custom-descriptors/br_on_cast_desc_eq.wast": (
                "df7810250ac9d865bbc7c85ee6b90eeb8bc26bda2bb06a656da655ba6ab9fa71", 122,
            ),
            "custom-descriptors/br_on_cast_desc_eq_fail.wast": (
                "4b0007c58b210a851164ed8064ffa80613f7b61ef9ef5444ab854e3e9dc28e2a", 122,
            ),
            "custom-descriptors/descriptors.wast": (
                "883371bb9c5decb3639a1873dcedffadeb785911807b04d9c05725d9744e2378", 61,
            ),
            "custom-descriptors/exact-casts.wast": (
                "430f9197c156ef2ca02a76d31ad096ab8c5fd4f63d2410e199e36c4026b3b7f1", 111,
            ),
            "custom-descriptors/exact-func-import.wast": (
                "a6c1a47608711595ba2a6aba2cc903525c60f746275fe59552aba7ffcc62f007", 33,
            ),
            "custom-descriptors/exact.wast": (
                "a8976cd4d33efeb4ad5d5449181f2c1a0be76f536d2d4c2c10e8974c533af24e", 40,
            ),
            "custom-descriptors/ref_cast_desc_eq.wast": (
                "4bbd5f473dbf51b4655b10fbec0866e9ebc365cbb588f422b45eaa12893f94da", 109,
            ),
            "custom-descriptors/ref_get_desc.wast": (
                "38f93a8a9e79672dfc9a70f7e6e42dc58e70e97b5580f4e1a2445d458fccb29b", 39,
            ),
            "custom-descriptors/struct_new_desc.wast": (
                "87afd1403c0786275c85ee769c936f3fc0b4499b60a8db29e1987571790375c5", 45,
            ),
        },
    ),
    "stack-switching": (
        "f0b43efd4952e6520592e4d601f2c271ea6cd659",
        {
            "stack-switching/cont.wast": (
                "56c54507314a51d03324ea985186ef4d04542cf5bc6e8fd6e7fa5d9b838d0c92", 78,
            ),
            "stack-switching/resume_throw.wast": (
                "e497296b7c55982d5bcf8b5e1ef38cb82f40b5435f93d3040bb6f400836ef01e", 27,
            ),
            "stack-switching/validation.wast": (
                "af30a9bc3dff8d53b90165802f9905e17ffcaf6620b0688492114cac30a5d204", 45,
            ),
            "stack-switching/validation_gc.wast": (
                "a684ce0a819c5ad61c96263fcd11ba952094ceec8146078c7560176e0785f8e9", 12,
            ),
        },
    ),
    "custom-page-sizes": (
        "61c873a1860acad2772539164f284cc5110f1b1b",
        {
            "custom-page-sizes/custom-page-sizes.wast": (
                "32f1b58bb5bd785d3edd6b85f0bbcbe08d0294accf22c239ab9c411fb8d2362c", 45,
            ),
            "custom-page-sizes/custom-page-sizes-invalid.wast": (
                "5db7bf24c58b0d5429fa3979ec2a6a901c6751bd3eaa679c4fd1b5dab1af6810", 23,
            ),
            "custom-page-sizes/memory_max.wast": (
                "70f40fb5e13b0e5f10ab60fba56decf802367fcda72e654a09855cb3243d93b9", 6,
            ),
            "custom-page-sizes/memory_max_i64.wast": (
                "f58373dd893fced0dfdfb9e43f2e7b02244c93c471585715b3164a596eb7d308", 6,
            ),
        },
    ),
    "compact-import-section": (
        "c968af8596355ad5ba4f78a1d2b291bd136ca249",
        {
            "compact-import-section/binary-compact-imports.wast": (
                "452ac0abf630264abffebf7a7542acacd918e597b5a89d73c41859e8229e0a1a", 18,
            ),
            "compact-import-section/imports-compact.wast": (
                "d21f2ce838ba1c377b6de07b5f58eb55b3e3acc96f301416fd31094203f05e86", 52,
            ),
        },
    ),
}


def quote_rounding(text):
    """Pass the original functions to kwasm. wasm-tools 1.264 cannot encode the new opcodes."""
    module, separator, assertions = text.partition("\n)\n")
    if not separator or not module.startswith("(module\n") or module.count("(func ") != 60:
        raise ValueError("Unexpected rounding module")
    fields = module.removeprefix("(module")
    # Keep every assertion on its original line, including the first one.
    quoted = json.dumps(fields).replace(r"\n", r"\0a")
    return "(module quote " + quoted + "\n" * module.count("\n") + separator + assertions


def stage(name, root):
    revision, cases = CORPORA[name]
    for path, (digest, _) in cases.items():
        quoted = name == "rounding-mode-control"
        dest = root / (path + ".source" if quoted else path)
        if not dest.is_file():
            url = f"repos/WebAssembly/{name}/contents/test/core/{path}?ref={revision}"
            data = subprocess.check_output(["gh", "api", "-H", "Accept: application/vnd.github.raw+json", url])
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError(f"{path} differs from pinned sha256")
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(data)
        elif hashlib.sha256(dest.read_bytes()).hexdigest() != digest:
            raise ValueError(f"{dest} differs from pinned sha256")
        if quoted:
            converted = quote_rounding(dest.read_text())
            target = root / path
            if target.exists() and target.read_text() != converted:
                raise ValueError(f"{target} differs from quoted pinned source")
            target.write_text(converted)
    if {p.relative_to(root).as_posix() for p in root.rglob("*.wast")} != set(cases):
        raise ValueError(f"Unexpected scripts under {root}")
    print(f"{name} {revision} verified {len(cases)} scripts in {root}")


# WAT declarations include definitions and nested thread commands. Binary
# and quote forms use the converter's bytes. Their count can differ from
# the number of positive module commands in the top-level manifest.
COMPOSED = {
    "compact-import-section": 23, "custom-page-sizes": 21,
    "stack-switching": 47, "custom-descriptors": 59,
    "threads": 51, "acquire-release-atomics": 25,
    "relaxed-dead-code-validation": 0, "rounding-mode-control": 0,
}


# Only request a Kotlin AOT pass for suites known to enter supported code.
# All other suites still replay through the JVM generator with fallback counters.
AOT_PROPOSALS = {
    "compact-import-section", "custom-page-sizes", "stack-switching", "custom-descriptors",
    "threads", "acquire-release-atomics",
}


def compiled_coverage(name, backend, output, required):
    prefix = f"kwasm {backend} installed"
    records = [line for line in output if line.startswith(prefix)]
    match = re.fullmatch(re.escape(prefix) + r" (\d+) functions with (\d+) entries",
                         records[0] if len(records) == 1 else "")
    if not match:
        raise ValueError(f"{name}: invalid execution counters for {backend}")
    functions, entries = map(int, match.groups())
    if (entries and not functions) or (required and not entries):
        raise ValueError(f"{name}: missing {backend} entry")
    return functions, entries


def execution(name, target, text, kotlin_aot=None):
    revision, cases = CORPORA[name]
    total = sum(n for _, n in cases.values())
    jvm = target == "jvmTest"
    modes = ["generated", "stepped", "deterministic"]
    if jvm:
        modes.append("JVM bytecode")
    if kotlin_aot is not None:
        modes.append("Kotlin AOT")
    output = text.splitlines()
    for mode in modes:
        lines = kotlin_aot.splitlines() if mode == "Kotlin AOT" else output
        prefix = f"kwasm {mode}" + ("" if jvm else " Native") + " TCK: "
        row = (f"{len(cases)} manifest(s), {total} command(s), {total} passed, "
               "0 failed, 0 excluded, 0 manifest error(s)")
        if [line for line in lines if line.startswith(prefix)] != [prefix + row]:
            raise ValueError(f"{target}/{name}: missing or inconsistent {mode} execution")
    result = dict(proposal=revision, manifests=len(cases), commands=total, modes=modes)
    if jvm:
        composed = f"kwasm WAT composer: {COMPOSED[name]} module(s), {total} commands passed"
        if [line for line in output if line.startswith("kwasm WAT composer:")] != [composed]:
            raise ValueError(f"{name}: WAT composition did not cover the expected declarations")
        functions, entries = compiled_coverage(name, "JVM bytecode", output, name in AOT_PROPOSALS)
        result.update(composed=COMPOSED[name], functions=functions, entries=entries)
    if kotlin_aot is not None:
        functions, entries = compiled_coverage(name, "Kotlin AOT", kotlin_aot.splitlines(), True)
        result["kotlinAot"] = dict(functions=functions, entries=entries)
    return result


def verify(name, root, targets=(), reports=None, kotlin_aot=False):
    _, cases = CORPORA[name]
    expected = {Path(path).with_suffix(".json"): n for path, (_, n) in cases.items()}
    actual = {p.relative_to(root): len(json.loads(p.read_bytes())["commands"]) for p in root.rglob("*.json")}
    if actual != expected:
        raise ValueError(f"Wrong proposal coverage, expected {expected}, found {actual}")
    print(f"{name} converted {sum(expected.values())} commands from {len(cases)} scripts")
    if targets:
        from pinned_wasm import save_evidence, test_output
        for target in targets:
            task = target.removeprefix(":tck:")
            aot = test_output(task, "KotlinAotCorpus") if kotlin_aot else None
            result = execution(name, task, test_output(task, "GeneratedSpecCorpus"), aot)
            save_evidence(reports, task, name, result)
            print(f"{task} {name} verified {result}")


TEST_TARGETS = ("jvmTest", "macosArm64Test", "iosSimulatorArm64Test", "linuxArm64Test", "linuxX64Test")
DIRECT_TARGETS = ("linuxX64", "linuxArm64", "macosArm64Test", "iosSimulatorArm64Test")


def coverage_rows(reports, targets):
    """Keep per-host compiled coverage distinct from interpreter-only fallback."""
    if not targets or len(set(targets)) != len(targets) or set(targets).difference(TEST_TARGETS + DIRECT_TARGETS):
        raise ValueError("choose distinct, supported proposal targets")
    revision = None
    for name, (proposal, scripts) in CORPORA.items():
        total = sum(n for _, n in scripts.values())
        for target in targets:
            path = reports / target / f"{name}.json"
            doc = json.loads(path.read_text())
            result = doc["results"]
            if revision is None:
                revision = doc["revision"]
            required = ["generated", "stepped", "deterministic"]
            if target == "jvmTest":
                required.append("JVM bytecode")
            if name in AOT_PROPOSALS:
                required.append("Kotlin AOT")
            if (not revision or doc["family"] != name or doc["target"] != target or doc["revision"] != revision or
                    result["proposal"] != proposal or result["modes"] != required or
                    result["manifests"] != len(scripts) or result["commands"] != total):
                raise ValueError(f"{path}: inconsistent suite or revision")
            aot = result.get("kotlinAot", {})
            if name in AOT_PROPOSALS and min(aot["functions"], aot["entries"]) < 1:
                raise ValueError(f"{path}: missing Kotlin AOT execution")
            if target == "jvmTest":
                if result["composed"] != COMPOSED[name] or (
                        name in AOT_PROPOSALS and min(result["functions"], result["entries"]) < 1):
                    raise ValueError(f"{path}: missing WAT or JVM execution")
            yield dict(suite=name, upstream=proposal, target=target, scripts=len(scripts), commands=total,
                       composed=result.get("composed"), jvmFunctions=result.get("functions"),
                       jvmEntries=result.get("entries"), kotlinFunctions=aot.get("functions"),
                       kotlinEntries=aot.get("entries"))


def stage_bundle(root, names):
    if not names or len(set(names)) != len(names):
        raise ValueError("choose distinct proposal corpora")
    for name in names:
        stage(name, root / name)
    expected = {root / name / rel for name in names for rel in CORPORA[name][1]}
    if set(root.rglob("*.wast")) != expected:
        raise ValueError(f"{root}: use a dedicated directory for the selected proposals")


def native_filter(name):
    tests = "*GeneratedSpecCorpusNativeTest.*SpecCorpus"
    if name in AOT_PROPOSALS:
        tests += ":*KotlinAotCorpusTest.kotlinAotExecutesTheSameCommands"
    return "--ktest_filter=" + tests


def native_execution(name, target, text):
    from verify_target_tests import native_test_output

    passed = native_test_output(text.splitlines())
    cases = {".".join(k.split(".")[-2:]): "\n".join(lines) for k, lines in passed.items()}
    aot = cases.pop("KotlinAotCorpusTest.kotlinAotExecutesTheSameCommands", None)
    if (aot is not None) != (name in AOT_PROPOSALS) or len(passed) != len(cases) + (aot is not None):
        raise ValueError(f"{name}: wrong Native tests or missing Kotlin AOT pass")
    output = []
    for mode in ("generated", "stepped", "deterministic"):
        lines = cases.pop(f"GeneratedSpecCorpusNativeTest.{mode}SpecCorpus", "")
        if f"kwasm {mode} Native TCK:" not in lines:
            raise ValueError(f"{name}: missing Native {mode} test")
        output.append(lines)
    if cases:
        raise ValueError(f"{name}: unexpected tests {sorted(cases)}")
    return execution(name, target, "\n".join(output), aot)


def run(name, root, tools, targets, reports, bundle=False):
    if not bundle:
        stage(name, root)
    aot = name in AOT_PROPOSALS
    args = ["./gradlew", "--max-workers=3", "--no-watch-fs", "-Pkotlin.compiler.execution.strategy=in-process",
            "-Pkwasm.validatedStackChecks=true", f"-Pkwasm.tck.proposal={name}",
            f"-Pkwasm.tck.wastDir={root.resolve()}", f"-Pkwasm.tck.wasmTools={tools.resolve(strict=True)}"]
    if bundle:
        args.append("-Pkwasm.tck.proposalBundle=true")
    if bundle or aot:
        args.append("-Pkwasm.tck.kotlinAot=true")
    for task in targets:
        args.extend([f":tck:{task}", "--tests", "*GeneratedSpecCorpus*"])
        if aot:
            args.extend(["--tests", "*KotlinAotCorpus*"])
    subprocess.run(args, check=True)
    generated = Path("wasm-tck/build/generated/tck")
    verify(name, generated / name if bundle else generated, targets, reports, aot)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    listing = commands.add_parser("list")
    listing.add_argument("--native-filters", action="store_true", help="print the Native filter beside each name")
    native = commands.add_parser("verify-native", help="check a full set of direct Native test logs")
    native.add_argument("generated", type=Path)
    native.add_argument("logs", type=Path)
    native.add_argument("target", choices=DIRECT_TARGETS)
    native.add_argument("--reports", type=Path, default=Path("build/proposal-reports"))
    table = commands.add_parser("table")
    table.add_argument("reports", type=Path)
    table.add_argument("output", type=Path)
    table.add_argument("--targets", nargs="+", required=True)
    replay = commands.add_parser("run")
    replay.add_argument("root", type=Path)
    replay.add_argument("--bundle", action="store_true", help="convert and link all requested suites once")
    replay.add_argument("--tools", type=Path, required=True)
    replay.add_argument("--names", nargs="+", choices=CORPORA, default=list(CORPORA))
    replay.add_argument("--targets", nargs="+", choices=TEST_TARGETS, required=True)
    replay.add_argument("--reports", type=Path, default=Path("build/proposal-reports"))
    for action in ("stage", "verify"):
        command = commands.add_parser(action)
        command.add_argument("name", choices=CORPORA)
        command.add_argument("root", type=Path)
        if action == "verify":
            command.add_argument("--targets", nargs="+")
            command.add_argument("--reports", type=Path)
            command.add_argument("--kotlin-aot", action="store_true")
    args = parser.parse_args()
    if args.action == "list":
        for name in CORPORA:
            print(name + (" " + native_filter(name) if args.native_filters else ""))
    elif args.action == "verify-native":
        from pinned_wasm import save_evidence
        for name in CORPORA:
            verify(name, args.generated / name)
            log = (args.logs / f"{name}.log").read_text()
            result = native_execution(name, args.target, log)
            save_evidence(args.reports, args.target, name, result)
            print(f"{args.target} {name} verified {result}")
    elif args.action == "stage":
        stage(args.name, args.root)
    elif args.action == "table":
        rows = list(coverage_rows(args.reports, args.targets))
        with args.output.open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=rows[0], lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)
    elif args.action == "run":
        if args.bundle:
            stage_bundle(args.root, args.names)
        for name in args.names:
            root = args.root if args.bundle else args.root / name
            run(name, root, args.tools, args.targets, args.reports, args.bundle)
    else:
        if (args.reports or args.kotlin_aot) and not args.targets:
            parser.error("--reports and --kotlin-aot require --targets")
        verify(args.name, args.root, args.targets, args.reports, args.kotlin_aot)

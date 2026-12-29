"""Classify JVM samples using the Kotlin SMAP from the measured runtime jar."""

import argparse
from collections import Counter
import csv
from pathlib import Path
import re
from zipfile import ZipFile

from host_samples import checked_profile, hot_frames, jvm_artifacts
from profiles import HERE


def smap(binary):
    marker = b"SMAP\n"
    pos = binary.find(marker)
    if pos < 0:
        return {}
    encoded = binary[pos:binary.index(b"*E\n", pos)].decode()
    files, lines = encoded.split("*L\n", 1)
    names = {int(i): file for i, file in re.findall(r"^\+ (\d+) (.+)$", files, re.MULTILINE)}
    mapping = {}
    for entry in lines.split("*S ", 1)[0].splitlines():
        match = re.fullmatch(r"(\d+)#(\d+)(?:,(\d+))?:(\d+)(?:,(\d+))?", entry)
        if not match:
            raise ValueError(f"unrecognized Kotlin line mapping {entry}")
        start, source, repeat, target, step = [int(x or 1) for x in match.groups()]
        for n in range(repeat):
            for k in range(step):
                mapping[target + step * n + k] = (names[source], start + n)
    return mapping


def blocks(source, spans):
    code = source.read_text().splitlines()
    result = {}
    for keyword, start, end in spans:
        line = next(i for i, text in enumerate(code) if start in text)
        stop = next(i for i in range(line + 1, len(code)) if end in code[i])
        result.update({i + 1: keyword for i in range(line, stop)})
    return result


def register_lines(root):
    source = root / "RegisterExecution.kt"
    portions = blocks(source, (
        ("register-decode", "val pos = pc * RegisterOp.WIDTH", "ScalarOp.MOVE ->"),
        ("numeric", "ScalarOp.NUMERIC ->", "RegisterOp.LOAD_TREE ->"),
        ("numeric", "ScalarOp.CHECKED ->", "ScalarOp.CALL ->"),
        ("numeric", "ScalarOp.MATCH ->", "ScalarOp.JUMP, ScalarOp.IF_TRUE"),
        ("numeric", "private fun IntArray.tryNumeric", "private fun moveArguments"),
        ("register-memory", "RegisterOp.LOAD_TREE ->", "ScalarOp.CHECKED ->"),
        ("register-memory", "ScalarOp.LOAD, ScalarOp.STORE ->", "else -> {"),
        ("register-memory", "private fun MemoryInstance.tryLoadPair", "private fun RegisterPlan.publish"),
        ("register-branch", "RegisterOp.STEP, RegisterOp.COPY_BACK ->", "ScalarOp.MATCH ->"),
        ("register-branch", "ScalarOp.JUMP, ScalarOp.IF_TRUE", "ScalarOp.LOAD, ScalarOp.STORE ->"),
        ("register-branch", "val target = a ushr 8", "        pc++"),
        ("register-call", "ScalarOp.CALL ->", "RegisterOp.STEP, RegisterOp.COPY_BACK ->"),
        ("checkpoint", "private inline fun RegisterPlan.nextCharge", "private inline fun RegisterPlan.run("),
    ))
    lines = source.read_text().splitlines()
    for i, line in enumerate(lines):
        if line.strip() == "if (checkpoints) {":
            # Include all backedge forms. The comparison and jump surrounding the poll stay branches.
            end = line.removesuffix("if (checkpoints) {") + "}"
            stop = next(j for j in range(i + 1, len(lines)) if lines[j] == end)
            portions.update({k + 1: "checkpoint" for k in range(i, stop + 1)})
        elif "checkpoints -> nextCharge(" in line or "if (checkpoints) charged" in line:
            portions[i + 1] = "checkpoint"
        elif line == "        pc++" and lines[i + 1:i + 3] == ["    }", "}"]:
            portions[i + 1] = "register-next"
    return portions


def classifier(archive, root):
    files = ("RegisterExecutionKt", "Interpreter")
    paths = {f"io/heapy/kwasm/{k}": smap(archive.read(f"io/heapy/kwasm/{k}.class")) for k in files}
    portions = {
        "RegisterExecution.kt": register_lines(root),
        "Interpreter.kt": blocks(root / "Interpreter.kt", (
            ("interpreter-decode", "val op = ir.operation(body, pc)", "val kind = Fusion.kind"),
            ("interpreter-fusion", "val kind = Fusion.kind", "if (checkpoints) {"),
            ("checkpoint", "if (paid) {", "if (op.changesControl || op.mayTrap)"),
            ("memory", "in 0x28..0x35 -> execLoad", "0x41 ->"),
            ("numeric", "in 0x45..0xC4 ->", "0xD0 ->"),
            ("reference", "0xD0 ->", "0xFC ->"),
            ("guest-call", "private inline fun transfer(", "if (dispatchGuestException("),
            ("interpreter-control", "if (executeIrControl(", "private fun refIsNull("),
            ("interpreter-control", "private fun pushControl(", "private fun select("),
        )),
    }

    def classify(names, lines):
        for method, line in zip(names, lines):
            owner, _, member = method.rpartition(".")
            # JFR can print a hidden class as a dotted binary name plus its VM identity.
            # Strip the suffix before extracting the simple name or this sample falls
            # through to the caller in CompiledFrame.
            owner = re.sub(r"(?:\+|/)0x[0-9a-fA-F]+(?:/\d+)?$", "", owner).replace(".", "/")
            if not owner.startswith("io/heapy/kwasm/"):
                continue
            short = owner.rsplit("/", 1)[-1]
            if short == "ExecutionCode" and member == "planFor":
                return "body-lookup"
            if short in ("GuestCallsKt", "HostImportsKt", "CallsKt", "InlineExecutionKt"):
                return "guest-call"
            if short.startswith(("Wasm_", "_Fixed")) or "/optimizing/generated/" in owner:
                return "generated"
            if short.startswith(("CompiledFrame", "CompiledBindings")):
                return "generated-transition"
            if short.startswith(("Checkpoint", "ExecutionMeter")):
                return "checkpoint"
            if short == "ControlFlowKt":
                return "interpreter-control"
            if short == "FusedInstructionsKt":
                return "interpreter-fusion"
            if short in ("ExecutionStack", "RuntimeObjectStack", "RuntimeValueStack", "RuntimeValueStackKt"):
                return "stack"
            if short in ("NumericHelpersKt", "NumericInstructionsKt"):
                return "numeric"
            if short.startswith(("MemoryInstance", "MemoryInstructionsKt")):
                return "memory"
            if short.startswith(("GcInstructions", "Reference", "GcObject", "StructObject", "ArrayObject")):
                return "reference"
            if owner in paths:
                file, source_line = paths[owner].get(line, ("", line))
                if file in ("NumericHelpers.kt", "NumericInstructions.kt", "I32Numeric.kt", "WideNumeric.kt"):
                    return "numeric"
                category = portions.get(file, {}).get(source_line)
                if category:
                    return category
                return "register-other" if short == "RegisterExecutionKt" else "interpreter-other"
            if owner.startswith("io/heapy/kwasm/ir/"):
                return "ir"
            return "runtime-other"
        return "host-other"

    return classify


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("build", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--source", type=Path, default=HERE.parents[1] / "wasm-core/src/wasm/core")
    parser.add_argument("--jfr", default="jfr")
    parser.add_argument("--record", action="append", required=True, help="policy=recording-root")
    parser.add_argument("--seconds", type=int, default=8)
    args = parser.parse_args()
    artifacts = jvm_artifacts(args.build)
    matches = [p for p in (args.build / "stage/lib").glob("core-jvm-*.jar")
               if "io/heapy/kwasm/RegisterExecutionKt.class" in ZipFile(p).namelist()]
    jar, = matches
    with ZipFile(jar) as archive:
        classify = classifier(archive, args.source)
    with args.output.open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow("case policy category samples total pct".split())
        for spec in args.record:
            label, root = spec.split("=", 1)
            for case in ("coremark", "kotlin"):
                counts = Counter()

                def visit(methods, lines):
                    counts[classify(methods, lines)] += 1

                recording = Path(root) / "jvm" / case / "vm.jfr"
                info = checked_profile(recording, label, case, args.seconds, artifacts)
                summary = hot_frames(args.jfr, recording, args.seconds, visit, info)
                if counts.total() != summary["total"]:
                    raise ValueError("unassigned samples")
                for key, n in counts.most_common():
                    writer.writerow([case, label, key, n, counts.total(), round(n * 100 / counts.total(), 3)])


if __name__ == "__main__":
    main()

"""Stage the pinned Wasm 3 scripts and verify the same directory coverage after conversion."""

import argparse
from dataclasses import dataclass
from functools import cache
import hashlib
import json
import os
from pathlib import Path
import shutil
import xml.etree.ElementTree as ET


@dataclass(frozen=True)
class Corpus:
    omit: tuple[str, ...]
    composed: int

    @property
    def scripts(self):
        return {key: n for key, n in COMMANDS.items() if key.parts[0] not in self.omit}


# Relative paths and command counts from the pinned converters. A directory
# total cannot detect a renamed scenario or two offsetting conversion errors.
COMMANDS = {
    Path(name): int(count)
    for name, count in (line.split() for line in Path(__file__).with_name("wg-3.0.txt").read_text().splitlines())
}
CORPORA = {
    "scalar": Corpus(("simd", "relaxed-simd"), 1658),
    "simd": Corpus(("relaxed-simd",), 2126),
    "core": Corpus((), 2134),
}
REQUIRED = "core"


# Execution opcodes in wg-3.0 interpreter/binary/decode.ml. Else and end delimit
# instruction sequences. A prefixed instruction uses (subopcode << 8) | prefix.
def core_opcodes():
    assigned = {*range(5), 8, 10, *range(12, 22), *range(26, 29), *range(31, 39),
                *range(0x28, 0xc5), *range(0xd0, 0xd7)}
    holes = {0x9a, 0xa2, 0xa5, 0xa6, 0xaf, 0xb0, 0xb2, 0xb3, 0xb4, 0xbb,
             0xc2, 0xc5, 0xc6, 0xcf, 0xd0, 0xd2, 0xd3, 0xd4, 0xe2, 0xee}
    for prefix, subs in ((0xfb, range(31)), (0xfc, range(18)), (0xfd, set(range(0x114)) - holes)):
        assigned.update(sub << 8 | prefix for sub in subs)
    return assigned


# This script only declares its four exported truncation functions.
TRUNCATIONS = {sub << 8 | 0xfd for sub in range(0x101, 0x105)}


def inventory(root, extension, corpus=CORPORA[REQUIRED]):
    paths = {path.relative_to(root) for path in root.rglob("*." + extension) if path.is_file()}
    expected = {name.with_suffix("." + extension): n for name, n in corpus.scripts.items()}
    if paths != expected.keys():
        missing = sorted(map(str, expected.keys() - paths))
        extra = sorted(map(str, paths - expected.keys()))
        raise SystemExit(f"unexpected {extension} coverage under {root}. Missing {missing}, extra {extra}")
    if extension == "json":
        for path, count in expected.items():
            manifest = json.loads((root / path).read_bytes())
            source = manifest.get("source_filename")
            if not isinstance(source, str) or Path(source).parts[-len(path.parts):] != path.with_suffix(".wast").parts:
                raise SystemExit(f"{path}: wrong source {source}")
            commands = manifest.get("commands")
            if not isinstance(commands, list) or len(commands) != count:
                raise SystemExit(f"{path}: expected {count} commands")
    return sorted(paths)


CORE_IMAGES = ("vector", "memory64", "continuation", "handoff", "segment", "descriptor", "threads", "numeric")
COMPONENT_IMAGES = ("pause", "fuel", "import", "timer", "write")
SERVICE_IMAGES = {2: "kotlin-proxy.wasm", 3: "http-service-echo.wasm"}


def source_digest(root):
    """Fingerprint local code and fixture definitions, including files outside the Git index."""
    paths = [root / name for name in ("settings.gradle.kts", "build.gradle.kts", "gradle.properties")]
    for folder in (root / "scripts", root / "gradle", *root.glob("wasm-*")):
        for directory, subdirs, files in os.walk(folder):
            subdirs[:] = [d for d in subdirs if not d.startswith(".") and
                          d not in ("build", "target", "node_modules", "__pycache__")]
            for name in files:
                p = Path(directory) / name
                if not name.startswith(".") and p.suffix not in (".md", ".csv", ".pyc"):
                    paths.append(p)
    digest = hashlib.sha256()
    for path in sorted(paths):
        if path.is_file():
            digest.update(path.relative_to(root).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


@cache
def evidence_revision():
    return os.getenv("GITHUB_SHA") or "sha256:" + source_digest(Path(__file__).resolve().parents[1])


def save_evidence(directory, target, family, results):
    if directory is None:
        return
    folder = directory / target
    folder.mkdir(parents=True, exist_ok=True)
    evidence = dict(revision=evidence_revision(), target=target, family=family, results=results)
    (folder / f"{family}.json").write_text(json.dumps(evidence, indent=2, sort_keys=True) + "\n")


def test_output(target, test_class):
    if target in ("linuxArm64", "linuxX64"):
        # Cross-compiled binaries can run directly, without a Gradle test task.
        arch = "arm64" if target == "linuxArm64" else "x64"
        return Path(f"artifacts/linux-{arch}.log").read_text()

    directory = Path("wasm-tck/build/test-results") / target
    reports = list(directory.glob(f"TEST-*{test_class}*Test.xml"))
    if len(reports) != 1:
        raise SystemExit(f"{target}: expected one {test_class} report, found {len(reports)}")
    suite = ET.parse(reports[0]).getroot()
    if any(int(suite.get(key, 0)) != 0 for key in ("errors", "failures", "skipped")):
        raise SystemExit(f"{target}: {test_class} contains errors, failures or skipped tests")
    return suite.findtext("system-out") or ""


def stage(source, destination, corpus=CORPORA[REQUIRED]):
    inventory(source, "wast", CORPORA["core"])
    paths = sorted(corpus.scripts)
    if destination.exists() and any(destination.iterdir()):
        raise SystemExit(f"staging directory must be empty: {destination}")
    for path in paths:
        target = destination / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / path, target)
    if inventory(destination, "wast", corpus) != paths:
        raise SystemExit("staged Wasm script paths differ from the pinned input")
    print(f"Staged {len(paths)} scripts from {source}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="pinned spec/test/core directory")
    parser.add_argument("destination", type=Path, help="empty staging directory")
    parser.add_argument("--corpus", choices=CORPORA, default=REQUIRED)
    args = parser.parse_args()
    stage(args.source, args.destination, CORPORA[args.corpus])

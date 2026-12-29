"""Persist completed process measurements outside the timed interval."""

import hashlib
import json
import math
import os
import time
from pathlib import Path


def add_options(parser):
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--checkpoint", action="store_true", help="record completed processes for recovery")
    mode.add_argument("--resume", action="store_true", help="reuse verified processes of a checkpointed run")


def artifact_hash(root):
    files = [root] if root.is_file() else sorted(p for p in root.rglob("*") if p.is_file())
    if not files:
        raise ValueError(f"{root}: missing staged binary")
    digest = hashlib.sha256()
    for path in files:
        digest.update(path.relative_to(root.parent).as_posix().encode() + b"\0")
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def command_artifacts(commands):
    files = {}
    for cmd in commands:
        if "-cp" in cmd:
            roots = [Path(p.removesuffix("*")) for p in cmd[cmd.index("-cp") + 1].split(os.pathsep)]
        else:
            roots = [Path(cmd[0])]
        for root in roots:
            if str(root) not in files:
                files[str(root)] = artifact_hash(root)
    return files


def bind(path, identity, resume):
    text = json.dumps(identity, sort_keys=True, indent=2, allow_nan=False) + "\n"
    if path.exists():
        if not resume or path.read_text() != text:
            raise ValueError(f"{path}: existing run or changed settings, inputs or host artifact")
    else:
        with path.open("x") as stream:
            stream.write(text)


def read(output, text):
    saved = json.loads(output.with_suffix(".process.json").read_text())
    if saved["log"] != hashlib.sha256(text.encode()).hexdigest():
        raise ValueError(f"{output}: changed measured output")
    return saved


def launch_load():
    """Optional admission check outside the timed interval. Leave completed trials untouched."""
    limit = os.environ.get("KWASM_STUDY_MAX_LOAD")
    if limit is not None:
        ceiling = float(limit)
        if not math.isfinite(ceiling) or ceiling <= 0:
            raise ValueError("KWASM_STUDY_MAX_LOAD must be a positive finite number")
    while True:
        try:
            load = os.getloadavg()[0]
        except (AttributeError, OSError):
            if limit is not None:
                raise RuntimeError("KWASM_STUDY_MAX_LOAD needs host load measurements")
            return None
        if limit is None or load <= ceiling:
            return load
        time.sleep(5)


def run(execute, command, output, env):
    receipt = output.with_suffix(".process.json")
    if receipt.exists():
        text = output.read_text()
        saved = read(output, text)
        if saved["command"] != command:
            raise ValueError(f"{output}: changed command")
        return text, saved["metrics"]
    if output.exists():
        raise ValueError(f"{output}: incomplete process, archive this log before retrying")
    # Keep host sampling outside the interval timed by execute().
    load = launch_load()
    started = time.time_ns()
    text, metrics = execute(command, output, env)
    pending = receipt.with_suffix(".tmp")
    pending.write_text(json.dumps(dict(command=command, metrics=metrics, startedNs=started, load=load,
                                       log=hashlib.sha256(text.encode()).hexdigest()), allow_nan=False))
    pending.replace(receipt)
    return text, metrics

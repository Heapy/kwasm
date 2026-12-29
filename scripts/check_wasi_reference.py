"""Replay the same pinned operations in the Wasmtime CLI, selecting every version explicitly."""
import argparse
import contextlib
import http.client
import io
import json
import os
from pathlib import Path
import platform
import re
import select
import shutil
import signal
import socket
import subprocess
import tarfile
import tempfile
import time

from wasi_components import FIXTURES, PINS, ROOT, artifact, release, sha


def tool(cache):
    os_name = {"Darwin": "macos", "Linux": "linux"}[platform.system()]
    cpu = {"arm64": "aarch64", "aarch64": "aarch64", "x86_64": "x86_64"}[platform.machine()]
    key = f"{cpu}-{os_name}"
    pin = PINS["wasmtime"]
    version = pin["version"]
    folder = f"wasmtime-v{version}-{key}"
    name = folder + ".tar.xz"
    data = artifact(release("wasmtime", version, name), cache / name, pin["binaryArchives"][key])
    binary = cache / folder / "wasmtime"
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:xz") as archive:
        binary.parent.mkdir(exist_ok=True)
        binary.write_bytes(archive.extractfile(f"{folder}/wasmtime").read())
        binary.chmod(0o755)
    return binary


def expect(actual, expected):
    if actual != expected:
        raise AssertionError(f"expected {str(expected)[:512]}, received {str(actual)[:1024]}")


@contextlib.contextmanager
def process(args):
    with subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, bufsize=0) as child:
        try:
            yield child
        finally:
            if child.poll() is None:
                child.kill()
                child.wait(timeout=10)


def read(stream, size=None):
    """Read exactly size bytes or one bounded line, without assuming packet boundaries."""
    until = time.monotonic() + 20
    data = bytearray()
    while len(data) < (size if size is not None else 4096):
        if not select.select([stream], [], [], max(0, until - time.monotonic()))[0]:
            raise TimeoutError(f"waiting for {size} bytes after {bytes(data)[:120]!r}")
        count = size - len(data) if size is not None else 1
        part = stream.recv(count) if isinstance(stream, socket.socket) else os.read(stream.fileno(), count)
        if not part:
            break
        data.extend(part)
        if size is None and data.endswith(b"\n"):
            break
    return bytes(data)


def options(binary, verb, row):
    api = "p3,http,cli"
    if any(k.startswith("wasi:sockets/") for k in row.get("imports", [])):
        if not (row.get("sha256") or row.get("generatedSha256")):
            raise ValueError("socket fixtures require a pinned digest")
        api += ",inherit-network"
        if any(k.startswith("wasi:sockets/ip-name-lookup@") for k in row["imports"]):
            api += ",allow-ip-name-lookup"
    return [binary, verb, "-S", api, "-W", "component-model-async,component-model-threading,component-model-async-stackful,component-model-more-async-builtins"]


def command(binary, row, suite, temp):
    spec = row["expect"]
    ops = spec.get("operations", [])
    run, wait = (ops[0], ops[-1]) if ops else (spec, spec)
    args = options(binary, "run", row)
    interface, patch = row["entry"].split("@")
    expect(interface, "wasi:cli/run")
    args.extend(["--invoke", f"{interface}.run@{patch}()"])
    for key, value in run.get("env", {}).items():
        args.extend(["--env", f"{key}={value}"])
    if "root" in run:
        expect(run["root"], "fs-tests.dir")
        image = shutil.copytree(suite / run["root"], temp / "fs")
        mount = run.get("mount", ".")
        if mount not in ("/", "."):
            raise ValueError(f"invalid guest mount {mount}")
        args.extend(["--dir", f"{image}::{mount}"])
    args.extend([suite / row["name"], *run.get("args", [])])
    with process(args) as child, contextlib.ExitStack() as stack:
        connections = {}
        for op in ops[1:-1]:
            kind = op["type"]
            data = op.get("payload", "").encode()
            key = op["id"]
            if kind == "write":
                expect(key, "stdin")
                child.stdin.write(data)
                child.stdin.flush()
            elif kind == "read":
                stream = {"stdout": child.stdout, "stderr": child.stderr}[key]
                expect(read(stream, len(data)), data)
            elif kind == "connect":
                expect(op["protocol_type"], "tcp")
                address = read(child.stdout).decode().strip()
                host, port = address.split(":")
                expect(host, "127.0.0.1")
                connections[key] = stack.enter_context(socket.create_connection((host, int(port)), timeout=10))
            elif kind == "send":
                connections[key].sendall(data)
            elif kind == "recv":
                expect(read(connections[key], len(data)), data)
            else:
                raise ValueError(f"unknown reference operation {kind}")
        stdout, stderr = child.communicate(timeout=30)
        expect(stderr, spec.get("stderr", "").encode())
        code = wait.get("exit_code", 0)
        # WAVE displays the result of run(). An explicit wasi:cli/exit terminates the process.
        exits = ("cli-exit.wasm", "consume-p3.wasm", "system-p2.wasm", "files-p2.wasm")
        expect(child.returncode, code if row["name"] in exits else 0)
        returned = b"" if child.returncode else b"err\n" if code else b"ok\n"
        expect(stdout, spec.get("stdout", "").encode() + returned)


def service(binary, row, suite):
    args = options(binary, "serve", row) + ["--addr", "127.0.0.1:0", suite / row["name"]]
    with process(args) as child:
        start = read(child.stderr)
        if row["expect"]["world"] == "wasi:http/middleware":
            # 'serve' supplies HTTP client imports, but cannot compose a custom next handler.
            if b"wasi:http/handler@0.3.3" not in start or child.wait(timeout=10) == 0:
                raise RuntimeError(f"review changed middleware support: {start!r}")
            return "wasmtime serve does not supply the next handler"
        match = re.fullmatch(rb"Serving HTTP on http://127\.0\.0\.1:(\d+)/\n", start)
        if not match:
            raise RuntimeError(start)
        port = int(match[1])
        for op in row["expect"]["operations"][1:-1]:
            kind = op["type"]
            if kind == "kill":
                expect(op["signal"], "SIGINT")
                child.send_signal(signal.SIGINT)
                continue
            expect(kind, "request")
            connection = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
            try:
                # The client fixture makes one POST back to this same ephemeral loopback listener.
                origin = f"http://127.0.0.1:{port}" if row["name"] == "client-p2.wasm" else "http://localhost"
                connection.request(op["method"], origin + op["path"], body=op.get("body", "").encode(),
                                   headers=op.get("headers", {}))
                response = connection.getresponse()
                expected = op["response"]
                expect(response.status, expected["status"])
                data = response.read()
                if "body" in expected:
                    expect(data, expected["body"].encode())
                for name, value in expected.get("headers", {}).items():
                    expect(response.getheader(name), value)
            finally:
                connection.close()
        child.communicate(timeout=15)
        expect(child.returncode, 0)
    return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=ROOT / "build/wasi-components")
    parser.add_argument("--wasmtime", type=Path)
    args = parser.parse_args()
    cache = args.cache.resolve()
    suite = cache / "suite"
    binary = args.wasmtime or tool(cache)
    version = subprocess.check_output([binary, "--version"], text=True).split()[1]
    expect(version, PINS["wasmtime"]["version"])
    results = []

    def compare(name, entry, run):
        row = dict(name=name, entry=entry)
        try:
            unsupported = run()
            row["result"] = "unsupported" if unsupported else "passed"
            if unsupported:
                row["reason"] = unsupported
        except Exception as error:
            row.update(result="failed", reason=str(error))
        print(f"{row['result']} {name} {entry} {row.get('reason', '')}", flush=True)
        results.append(row)

    for minor in (2, 3):
        data = (FIXTURES / f"p{minor}.json").read_bytes()
        expect((suite / f"p{minor}.json").read_bytes(), data)
        for row in json.loads(data):
            digest = row.get("sha256") or row.get("generatedSha256")
            if digest:
                expect(sha((suite / row["name"]).read_bytes()), digest)
            with tempfile.TemporaryDirectory() as temp:
                def run():
                    if row["entry"].startswith("wasi:http/"):
                        return service(binary, row, suite)
                    return command(binary, row, suite, Path(temp))
                compare(row["name"], row["entry"], run)

    for name, call, expected in [
        ("cancel-child", "run(false)", b"4\n"), ("cancel-child", "run(true)", b"3\n"),
        ("threads", "run(0)", b"42\n"), ("nested", "first.add(16, 26)", b"42\n"),
        *[(name, call, expected) for name in ("portable-component", "portable-core-start")
          for call, expected in (("timer()", b"42\n"), ("send()", b"hello world11\n"))],
        *[("strings", f'{encoding}("abc✅")', '"abc✅"\n'.encode()) for encoding in ("utf", "wide", "compact")],
    ]:
        def invoke():
            cli = options(binary, "run", {}) + ["--invoke", call, cache / f"{name}.wasm"]
            run = subprocess.run(cli, capture_output=True, timeout=20)
            if (name == "portable-component" and run.returncode != 0 and
                    b"support for component model `value`s is not enabled" in run.stderr):
                return "component start values unavailable"
            if run.returncode:
                raise RuntimeError(run.stderr[:512].decode(errors="replace"))
            expect(run.stdout, expected)
        compare(name + ".wasm", call, invoke)
    for call, reason in [("misaligned()", b"return pointer not aligned"),
                         ("past-end()", b"pointer out of bounds of memory")]:
        def trap():
            cli = options(binary, "run", {}) + ["--invoke", call, cache / "strings.wasm"]
            result = subprocess.run(cli, capture_output=True, timeout=20)
            if result.returncode == 0 or reason not in result.stderr:
                raise RuntimeError(f"expected trap {reason!r}: {result.stderr[:512]!r}")
        compare("strings.wasm", call, trap)
    report = {"wasmtime": version, "cases": results}
    (cache / "reference.json").write_text(json.dumps(report, indent=2) + "\n")
    for result in ("passed", "failed", "unsupported"):
        print(f"{result}: {sum(r['result'] == result for r in results)}")
    if any(row["result"] == "failed" for row in results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()

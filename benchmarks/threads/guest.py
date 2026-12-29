"""Compile the pinned EEMBC multi-context driver and the kwasm thread port unchanged between hosts."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess

HERE = Path(__file__).resolve().parent
SOURCES = {
    "coremark.h": "42642b9a06c7ed2b3bd9eda971b7c3868c4f5d27bf7ef6c4bba11291a0c2598a",
    "core_main.c": "17884c93c5b94378eb0ff02b4df3725756cf2addb9b8cbcaa6200a4649ff5ca7",
    "core_list_join.c": "ca00e4e010ece47d7f040cb92aa50a95345a00d3171b59d088f6b243be06ce7b",
    "core_state.c": "f4b84bb0a3452c45a4daa664ab502bfdccbd31cb57d93e9ac490c60937717a4e",
    "core_util.c": "a3fbfcb9bb943b638624b8ece01c5836dd56a96d7bcde2697b248d077447327f",
    "core_matrix.c": "ecdff717b5a5c4907d221a606760e25499899cbf617582c05d40db71c91351e4",
    "barebones/core_portme.h": "4a789446774e9327126768b2379d7619f8ffd11d9a2afecc37126565486aac5a",
}


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def build(directory, llvm, tools):
    commit = json.loads((HERE.parent / "upstreams.lock.json").read_text())["sources"]["coremark"]["commit"]
    root = directory / "coremark"
    root.mkdir(exist_ok=True, parents=True)
    for name, sha in SOURCES.items():
        path = root / Path(name).name
        if not path.exists():
            uri = f"repos/eembc/coremark/contents/{name}?ref={commit}"
            raw = subprocess.check_output(["gh", "api", "-H", "Accept: application/vnd.github.raw+json", uri])
            if digest(raw) != sha:
                raise ValueError(f"{name} download changed")
            path.write_bytes(raw)
        if digest(path.read_bytes()) != sha:
            raise ValueError(f"{name} source changed")
    common = ["--target=wasm32", "-O3", "-matomics", "-mbulk-memory", "-ffreestanding",
              "-ffunction-sections", "-fdata-sections", "-fno-ident"]
    cpp = ["-DMULTITHREAD=4", "-DMAIN_HAS_NOARGC=1", "-Dmain=core_main", "-DHAS_FLOAT=0",
           '-DPARALLEL_METHOD="wasi-threads"', '-DCOMPILER_FLAGS="-O3"', "-include", "stddef.h", "-I", root]
    objects = []
    for source in [root / name for name in SOURCES if name.endswith(".c")] + [HERE / "port.c", HERE / "entry.s"]:
        obj = directory / (source.stem + ".o")
        objects.append(obj)
        subprocess.run([llvm / "clang", *common, *(cpp if source.suffix == ".c" else []),
                        "-c", source, "-o", obj], check=True)
    wasm = directory / "threads.wasm"
    subprocess.run([llvm / "lld", "-flavor", "wasm", "--no-entry", "--shared-memory", "--import-memory",
                    "--export=wasi_thread_start", "--initial-memory=262144", "--max-memory=262144",
                    "--strip-all", "--gc-sections", *objects, "-o", wasm], check=True)
    subprocess.run([tools, "validate", "--features", "threads", wasm], check=True)
    report = dict(coremark=commit, clang=subprocess.check_output([llvm / "clang", "--version"], text=True).splitlines()[0],
                  port=digest((HERE / "port.c").read_bytes()), entry=digest((HERE / "entry.s").read_bytes()),
                  sha256=digest(wasm.read_bytes()), bytes=wasm.stat().st_size)
    (directory / "guest.json").write_text(json.dumps(report, indent=2) + "\n")
    print(report)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--llvm", type=Path, required=True, help="directory with clang and lld including wasm32")
    parser.add_argument("--tools", type=Path, required=True)
    args = parser.parse_args()
    build(args.directory, args.llvm, args.tools)

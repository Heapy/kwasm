"""Build the two deterministic, bounded wasm-smith inputs for nightly testing."""

import argparse
import hashlib
from pathlib import Path
import subprocess


PROFILES = {"fuzz-corpus": 8, "extended-corpus": 128}


def seed_bytes(seed: str, index: int, rounds: int) -> bytes:
    # Preserve the original printf | sha256sum | xxd stream byte for byte.
    return b"".join(
        hashlib.sha256(f"{seed}:{index}:{step}\n".encode("utf-8")).digest()
        for step in range(rounds)
    )


def generate(tool: Path, output: Path, seed: str, count: int) -> None:
    if not 1 <= count <= 512:
        raise ValueError("the module count per corpus must be between 1 and 512")
    config = Path(__file__).resolve().parents[1] / "wasm-tck" / "fuzz"
    for profile in PROFILES:
        directory = output / profile
        if directory.exists() and any(directory.iterdir()):
            raise ValueError(f"refusing to mix existing modules with new inputs in {directory}")

    for profile, rounds in PROFILES.items():
        directory = output / profile
        directory.mkdir(parents=True, exist_ok=True)
        for index in range(count):
            module = directory / f"{index:04d}.wasm"
            subprocess.run(
                [
                    str(tool), "smith",
                    "--config", str(config / "wasm-smith.json"),
                    "--exports", str(config / "scalar-exports.wat"),
                    "--ensure-termination", "--fuel", "64", "--output", str(module),
                ],
                input=seed_bytes(seed, index, rounds),
                check=True,
            )
            subprocess.run([str(tool), "validate", str(module)], check=True)
        if len(list(directory.glob("*.wasm"))) != count:
            raise ValueError(f"incomplete {profile} corpus")
        print(f"Validated {count} modules in {profile} with {rounds * 32} seed bytes each")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--seed", required=True)
    parser.add_argument("--count", type=int, required=True)
    args = parser.parse_args()
    generate(args.tool, args.output, args.seed, args.count)

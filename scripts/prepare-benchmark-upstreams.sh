#!/usr/bin/env bash
set -euo pipefail

ROOT_DIRECTORY="$(
  cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
  pwd
)"
readonly ROOT_DIRECTORY
pins="$(python3 - "${ROOT_DIRECTORY}/benchmarks/upstreams.lock.json" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    chasm = json.load(source)["sources"]["chasm"]
fixture = chasm["coreMarkFixture"]
print(chasm["commit"], fixture["path"], fixture["sha256"])
PY
)"
read -r commit fixture sha256 <<< "$pins"
readonly directory="${ROOT_DIRECTORY}/build/upstreams/coremark/${sha256}"
readonly output="${directory}/coremark.wasm"

# Only the fixed Wasm bytes are needed. Keep any local Chasm checkout intact.
if [[ ! -f "$output" ]] || [[ "$(shasum -a 256 "$output" | awk '{print $1}')" != "$sha256" ]]; then
  mkdir -p "$directory"
  temporary="$(mktemp "${directory}/coremark.wasm.XXXXXX")"
  trap 'rm -f -- "$temporary"' EXIT
  curl --fail --silent --show-error --location --retry 3 \
    "https://raw.githubusercontent.com/CharlieTap/chasm/${commit}/${fixture}" \
    --output "$temporary"
  actual="$(shasum -a 256 "$temporary" | awk '{print $1}')"
  if [[ "$actual" != "$sha256" ]]; then
    echo "CoreMark fixture SHA-256 is ${actual}; expected ${sha256}" >&2
    exit 1
  fi
  mv -- "$temporary" "$output"
fi

printf '%s\n' "$output"

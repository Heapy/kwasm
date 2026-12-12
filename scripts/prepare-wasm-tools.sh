#!/usr/bin/env bash
# Resolve the test-only fallback for spec scripts the pinned WABT cannot parse.
set -euo pipefail

readonly version="1.264.0"
readonly root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64)
    platform="aarch64-macos"
    digest="d62e818727b3ee2d7c90835ab8cf6f0c5aea3eb14e02ea883dc8332b8ee6a3f1"
    ;;
  Darwin-x86_64)
    platform="x86_64-macos"
    digest="e020bcf6662325d98a3d95ada4650e8195aad2e466458b08d967b75ca02e8192"
    ;;
  Linux-aarch64 | Linux-arm64)
    platform="aarch64-linux"
    digest="1646cc35fb7c740c466595608588ee82e98b09f46b3976c6c79340c942df5bda"
    ;;
  Linux-x86_64)
    platform="x86_64-linux"
    digest="cd8f0476b2cf39b5ea938b1617cfd26b288323049ba623db111b49da718fd4a1"
    ;;
  *)
    echo "Unsupported wasm-tools host $(uname -s)-$(uname -m)" >&2
    exit 1
    ;;
esac

readonly distribution="wasm-tools-${version}-${platform}"
readonly directory="${root}/build/upstreams/wasm-tools/${distribution}"
readonly archive="${directory}/${distribution}.tar.gz"
mkdir -p "$directory"
temporary="$(mktemp -d "${directory}/install.XXXXXX")"
trap 'rm -rf "$temporary"' EXIT

if [[ ! -f "$archive" ]]; then
  curl --fail --location --silent --show-error --retry 3 \
    "https://github.com/bytecodealliance/wasm-tools/releases/download/v${version}/${distribution}.tar.gz" \
    --output "$temporary/download"
  source_archive="$temporary/download"
else
  source_archive="$archive"
fi
if [[ "$(shasum -a 256 "$source_archive" | awk '{print $1}')" != "$digest" ]]; then
  echo "Unexpected SHA-256 for ${distribution}.tar.gz" >&2
  exit 1
fi
tar -xOzf "$source_archive" "${distribution}/wasm-tools" > "$temporary/wasm-tools"
chmod 755 "$temporary/wasm-tools"
if [[ "$source_archive" != "$archive" ]]; then
  mv "$source_archive" "$archive"
fi
mv "$temporary/wasm-tools" "$directory/wasm-tools"
printf '%s\n' "$directory/wasm-tools"

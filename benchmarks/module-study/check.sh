#!/usr/bin/env bash
# Run from the repository root with JAVA_HOME set to JDK 17.
set -euo pipefail

case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) target=macosArm64 ;;
  Linux-aarch64) target=linuxArm64 ;;
  Linux-x86_64) target=linuxX64 ;;
  *) echo "Unsupported host for desktop machine templates" >&2; exit 1 ;;
esac
study=benchmarks/module-study
ffi=$study/src/nativeInterop/cinterop
mkdir -p build/module-study
run=$(mktemp -d build/module-study/check.XXXXXXXX)
python3 "$study/stage.py" "$run/inputs" "$run/vm" --hosts jvm --prepare --java "$JAVA_HOME/bin/java"
wasm_tools=${WASM_TOOLS:-$(bash scripts/prepare-wasm-tools.sh)}
"$wasm_tools" parse "$study/src/commonTest/relocated.wat" -o "$run/inputs/relocated.wasm"
clang -Wall -Wextra -Werror -O3 -I"$ffi" "$study/abi.c" "$ffi/jit.c" "$ffi/stencils.S" -ldl -o "$run/abi"
"$run/abi"

check() {
  local platform=$1 policies=$2
  shift 2
  ./gradlew --stacktrace -Pkwasm.moduleStudy=true -Pkwasm.validatedStackChecks=true \
    -Pkwasm.moduleInputs="$run/inputs" -Pkwasm.moduleCases=scalar,audio,suspend,relocated \
    -Pkwasm.moduleNative="$platform" -Pkwasm.modulePolicies="$policies" :module-study:clean "$@"
  python3 scripts/verify_target_tests.py "$@"
  if [[ -d $study/build/test-results ]]; then
    cp -R "$study/build/test-results" "$run/$platform"
  fi
}
check none class,jit,jit-closed,kotlin,baseline :module-study:jvmTest
check "$target" c,llvm,clang,patch,kotlin,baseline ":module-study:${target}Test"
if [[ $target == macosArm64 ]]; then
  for platform in iosSimulatorArm64 iosArm64; do
    task=iosSimulatorArm64Test
    if [[ $platform == iosArm64 ]]; then task=linkDebugTestIosArm64; fi
    check "$platform" c,llvm,kotlin ":module-study:$task"
    archive="$study/build/foreign/$platform/libkwasm.a"
    symbols=$(nm -g "$archive")
    test "$(grep -Ec ' T _kwasm_(c|llvm)_' <<< "$symbols")" = 10
    if grep -Eq ' _kw_(patch|clang|release)| _dlopen' <<< "$symbols"; then
      echo "Dynamic loader present in $archive" >&2
      exit 1
    fi
  done
fi

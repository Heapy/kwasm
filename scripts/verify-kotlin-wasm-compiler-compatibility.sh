#!/usr/bin/env bash

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPOSITORY_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
readonly SCRIPT_DIR REPOSITORY_ROOT

# Follow the same compiler pin as the runtime test. Update the previous
# release when advancing to a new Kotlin line:
# https://kotlinlang.org/docs/releases.html#release-history
CURRENT_KOTLIN_VERSION="$(sed -n 's/^kotlin = "\([^"]*\)"$/\1/p' "$REPOSITORY_ROOT/gradle/libs.versions.toml")"
readonly CURRENT_KOTLIN_VERSION
readonly PREVIOUS_KOTLIN_VERSION="2.4.21"
if [[ ! "$CURRENT_KOTLIN_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ || "$CURRENT_KOTLIN_VERSION" == "$PREVIOUS_KOTLIN_VERSION" ]]; then
    echo "Expected a single stable Kotlin version distinct from $PREVIOUS_KOTLIN_VERSION in gradle/libs.versions.toml" >&2
    exit 1
fi
readonly CURRENT_LEGACY_ROW="$CURRENT_KOTLIN_VERSION-legacy-eh"
readonly CURRENT_NEW_ROW="$CURRENT_KOTLIN_VERSION-new-eh"
readonly PREVIOUS_LEGACY_ROW="$PREVIOUS_KOTLIN_VERSION-legacy-eh"
readonly PREVIOUS_NEW_ROW="$PREVIOUS_KOTLIN_VERSION-new-eh"
WORK_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/kwasm-kotlin-wasm-compat.XXXXXX")"
readonly WORK_ROOT
readonly CURRENT_LEGACY_CHECKOUT="$WORK_ROOT/kotlin-$CURRENT_LEGACY_ROW"
readonly PREVIOUS_CHECKOUT="$WORK_ROOT/kotlin-$PREVIOUS_KOTLIN_VERSION"
readonly CURRENT_LEGACY_PROJECT_CACHE="$WORK_ROOT/project-cache-$CURRENT_LEGACY_ROW"
readonly PREVIOUS_PROJECT_CACHE="$WORK_ROOT/project-cache-$PREVIOUS_KOTLIN_VERSION"
readonly CURRENT_LEGACY_BINARY="$WORK_ROOT/$CURRENT_LEGACY_ROW.wasm"
readonly PREVIOUS_LEGACY_BINARY="$WORK_ROOT/$PREVIOUS_LEGACY_ROW.wasm"
readonly PREVIOUS_NEW_BINARY="$WORK_ROOT/$PREVIOUS_NEW_ROW.wasm"
readonly FIXTURE_RELATIVE_PATH="wasm-bindgen-api/build/compileSync/wasmWasi/test/testDevelopmentExecutable/kotlin/kwasm-bindgen-api-test.wasm"

cleanup() {
    if [[ "${KWASM_COMPAT_KEEP_WORK:-0}" == "1" ]]; then
        echo "Preserving isolated compiler checkouts: $WORK_ROOT"
    else
        rm -rf -- "$WORK_ROOT"
    fi
}
trap cleanup EXIT

copy_source_checkout() {
    local destination="$1"
    mkdir -p "$destination"
    (
        cd "$REPOSITORY_ROOT"
        tar \
            --exclude='./.git' \
            --exclude='./.claude' \
            --exclude='./.idea' \
            --exclude='./projects' \
            --exclude='./.gradle' \
            --exclude='./.kotlin' \
            --exclude='./build' \
            --exclude='*/build' \
            -cf - .
    ) | (
        cd "$destination"
        tar -xf -
    )
}

build_fixture() {
    local checkout="$1"
    local project_cache="$2"
    local output="$3"
    local exception_mode="$4"
    local version="$5"
    local label="$version-$exception_mode-eh"
    local -a gradle_arguments=(
        --project-dir "$checkout"
        --project-cache-dir "$project_cache"
        "-Pkwasm.kotlinVersion=$version"
        --no-daemon
        --no-build-cache
        --no-configuration-cache
        --stacktrace
        :bindgen-api:clean
        :bindgen-api:compileTestDevelopmentExecutableKotlinWasmWasi
    )
    if [[ "$exception_mode" == "new" ]]; then
        gradle_arguments+=("-Pkwasm.kotlinWasmUseNewExceptionProposal=true")
    else
        gradle_arguments+=("-Pkwasm.kotlinWasmUseNewExceptionProposal=false")
    fi

    echo "Building wasmWasi compatibility row $label"
    "$checkout/gradlew" "${gradle_arguments[@]}"

    local fixture="$checkout/$FIXTURE_RELATIVE_PATH"
    if [[ ! -s "$fixture" ]]; then
        echo "Compatibility row $label did not produce the expected wasmWasi fixture" >&2
        exit 1
    fi
    cp "$fixture" "$output"
}

copy_source_checkout "$CURRENT_LEGACY_CHECKOUT"
copy_source_checkout "$PREVIOUS_CHECKOUT"

build_fixture \
    "$CURRENT_LEGACY_CHECKOUT" \
    "$CURRENT_LEGACY_PROJECT_CACHE" \
    "$CURRENT_LEGACY_BINARY" \
    legacy \
    "$CURRENT_KOTLIN_VERSION"
build_fixture \
    "$PREVIOUS_CHECKOUT" \
    "$PREVIOUS_PROJECT_CACHE" \
    "$PREVIOUS_LEGACY_BINARY" \
    legacy \
    "$PREVIOUS_KOTLIN_VERSION"
build_fixture \
    "$PREVIOUS_CHECKOUT" \
    "$PREVIOUS_PROJECT_CACHE" \
    "$PREVIOUS_NEW_BINARY" \
    new \
    "$PREVIOUS_KOTLIN_VERSION"

readonly TEST_CLASS=io.heapy.kwasm.bindgen.runtime.KotlinWasmCompilerCompatibilityTest
test_tasks=(:bindgen-runtime:jvmTest --tests "$TEST_CLASS")
native_task=""
case "$(uname -s)-$(uname -m)" in
    Darwin-arm64) native_task=macosArm64Test ;;
    Linux-x86_64) native_task=linuxX64Test ;;
    Linux-aarch64|Linux-arm64) native_task=linuxArm64Test ;;
esac
if [[ -n "$native_task" ]]; then
    test_tasks+=(":bindgen-runtime:$native_task")
fi

echo "Executing all four Kotlin/Wasm compiler and exception-encoding rows in kwasm"
(
    cd "$REPOSITORY_ROOT"
    ./gradlew \
        --no-daemon \
        --no-build-cache \
        --no-configuration-cache \
        --stacktrace \
        :bindgen-api:clean \
        "${test_tasks[@]}" \
        "-Pkwasm.profileGuestHeap=${KWASM_PROFILE_GUEST_HEAP:-false}" \
        "-Pkwasm.kotlinWasmCompatibilityBinaries=$CURRENT_LEGACY_BINARY:$PREVIOUS_LEGACY_BINARY:$PREVIOUS_NEW_BINARY" \
        "-Pkwasm.kotlinWasmCompatibilityVersions=$CURRENT_LEGACY_ROW,$PREVIOUS_LEGACY_ROW,$PREVIOUS_NEW_ROW" \
        "-Pkwasm.kotlinWasmCompatibilityRequiredVersions=$CURRENT_NEW_ROW,$CURRENT_LEGACY_ROW,$PREVIOUS_LEGACY_ROW,$PREVIOUS_NEW_ROW"
)

verify_compiler_rows() {
    local task="$1" class_name="$2" compiler_row
    local result="$REPOSITORY_ROOT/wasm-bindgen-runtime/build/test-results/$task/TEST-$class_name.xml"
    if [[ ! -f "$result" ]]; then
        echo "Missing Kotlin/Wasm compatibility results for $task" >&2
        exit 1
    fi
    for compiler_row in "$CURRENT_NEW_ROW" "$CURRENT_LEGACY_ROW" "$PREVIOUS_LEGACY_ROW" "$PREVIOUS_NEW_ROW"; do
        if ! grep -Fq "KWASM_KOTLIN_WASM_COMPATIBILITY_PASS compiler=$compiler_row" "$result"; then
            echo "Missing executed compatibility row for $task and $compiler_row" >&2
            exit 1
        fi
    done
    echo "Verified all compiler rows on $task"
}

verify_compiler_rows jvmTest "$TEST_CLASS"
if [[ -n "$native_task" ]]; then
    verify_compiler_rows "$native_task" "$native_task.$TEST_CLASS"
fi

echo "Verified Kotlin/Wasm compiler rows: $CURRENT_NEW_ROW, $CURRENT_LEGACY_ROW, $PREVIOUS_LEGACY_ROW, $PREVIOUS_NEW_ROW"

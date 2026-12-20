#!/usr/bin/env bash
# Compile against the runtime jars staged by register_study.py.
set -euo pipefail
stage=${1:?path to the staged C variant}
output=${2:?output directory}
mkdir -p "$output"
jars=("$stage"/jvm/lib/*.jar)
source="$(dirname "$0")/ColdCli.kt"
if [[ "${3:-}" == "--inert-v128" ]]; then
    # Match the CLI's validator on the pre-SIMD revision.
    sed 's/ModuleValidationLimits()/ModuleValidationLimits(allowInertV128Types = true)/' "$source" > "$output/ColdCli.kt"
    source="$output/ColdCli.kt"
fi
kotlinc -Xjdk-release=17 -cp "$(IFS=:; echo "${jars[*]}")" "$source" -d "$output/command.jar"

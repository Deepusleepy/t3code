#!/bin/sh
set -eu
script_dir="$(cd "$(dirname "$0")" && pwd)"
export JAVA_HOME="${GATES_JAVA_HOME:-${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}}"
export HEAVY_LOCK="${HEAVY_LOCK:-/Users/deepu/Developer/Sandbox/Scratchpad/android-native-2026-12-15/heavy.lock}"
exec python3 -B "$script_dir/paired_bench.py" "$@"

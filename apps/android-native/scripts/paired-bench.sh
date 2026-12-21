#!/bin/sh
set -eu
script_dir="$(cd "$(dirname "$0")" && pwd)"
export JAVA_HOME="${GATES_JAVA_HOME:-${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}}"
export HEAVY_LOCK="${HEAVY_LOCK:-$HOME/.t3code-android-heavy.lock}"
exec python3 -B "$script_dir/paired_bench.py" "$@"

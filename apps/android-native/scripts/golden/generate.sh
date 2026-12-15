#!/bin/sh
# Regenerates the golden wire fixtures from the repo's real contracts. Rerun after every upstream
# merge; a diff in core/src/jvmTest/resources/golden is protocol drift. Pass --check to fail on drift.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../../.." && pwd)
target="$repo/apps/android-native/core/src/jvmTest/resources/golden"
if [ "${1:-}" = "--check" ]; then
  out=$(mktemp -d)
  trap 'rm -rf "$out"' EXIT
  (cd "$repo/packages/contracts" && OUT="$out" SEEDS="$here/seeds" node --input-type=module-typescript < "$here/generate.ts")
  diff -r "$target" "$out"
else
  (cd "$repo/packages/contracts" && OUT="$target" SEEDS="$here/seeds" node --input-type=module-typescript < "$here/generate.ts")
fi

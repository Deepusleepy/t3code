#!/bin/sh
# Regenerates the golden wire fixtures from the repo's real contracts. Rerun after every upstream
# merge; a diff in core/src/commonTest/resources/golden is protocol drift. Pass --check to fail on drift.
# The contracts need installed dependencies: set T3_CONTRACTS_REPO to a checkout that has them when this one does not.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../../.." && pwd)
target="$repo/apps/android-native/core/src/commonTest/resources/golden"
contracts="${T3_CONTRACTS_REPO:-$repo}/packages/contracts"
if [ "${1:-}" = "--check" ]; then
  out=$(mktemp -d)
  trap 'rm -rf "$out"' EXIT
  (cd "$contracts" && OUT="$out" SEEDS="$here/seeds" node --input-type=module-typescript < "$here/generate.ts")
  diff -r "$target" "$out"
else
  (cd "$contracts" && OUT="$target" SEEDS="$here/seeds" node --input-type=module-typescript < "$here/generate.ts")
fi

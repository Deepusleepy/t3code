#!/bin/sh
# Regenerates the golden wire fixtures and the plain lane's wire types from the repo's real contracts. Rerun after every upstream
# merge; a diff in core/src/commonTest/resources/golden or in the generated Kotlin is protocol drift. Pass --check to fail on drift.
# The contracts need installed dependencies: set T3_CONTRACTS_REPO to a checkout that has them when this one does not.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../../.." && pwd)
core="$repo/apps/android-native/core/src"
target="$core/commonTest/resources/golden"
plain_main="$core/commonMain/kotlin/dev/deepu/fast/core/lane/wire/PlainWire.kt"
plain_test="$core/commonTest/kotlin/dev/deepu/fast/core/lane/wire/PlainCases.kt"
contracts="${T3_CONTRACTS_REPO:-$repo}/packages/contracts"
run() {
  (cd "$contracts" && OUT="$1" SEEDS="$here/seeds" node --input-type=module-typescript < "$here/generate.ts")
  (cd "$contracts" && HERE="$here" SEEDS="$here/seeds" PLAIN_FIXTURES="$1/plain" PLAIN_MAIN="$2" PLAIN_TEST="$3" node --input-type=module-typescript < "$here/plain.ts")
}
if [ "${1:-}" = "--check" ]; then
  out=$(mktemp -d)
  trap 'rm -rf "$out"' EXIT
  run "$out/golden" "$out/PlainWire.kt" "$out/PlainCases.kt"
  diff -r "$target" "$out/golden"
  diff "$plain_main" "$out/PlainWire.kt"
  diff "$plain_test" "$out/PlainCases.kt"
else
  run "$target" "$plain_main" "$plain_test"
fi

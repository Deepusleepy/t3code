#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
lock=${HEAVY_LOCK:-$HOME/.t3code-android-heavy.lock}
export JAVA_HOME=${GATES_JAVA_HOME:-/opt/homebrew/opt/openjdk@17}

python3 -B -m unittest discover -s scripts -p test_paired_bench.py

gradle() {
  echo "== ./gradlew -q $*"
  lockf -k "$lock" ./gradlew -q "$@"
}

counts() {
  for kind in tests failures errors skipped; do
    printf '%s=%s ' "$kind" "$(cat "$1"/*.xml | grep -o "<testsuite [^>]*" | grep -o " $kind=\"[0-9]*\"" | tr -dc '0-9\n' | awk '{ n += $1 } END { print n + 0 }')"
  done
  echo "($1)"
}

gradle -PbenchParallel=true :core:hostBench :core:jvmTest --rerun :core:compileKotlinIosArm64 :core:compileTestKotlinIosArm64 :app:testDebugUnitTest --rerun :app:compileDebugKotlin
counts core/build/test-results/jvmTest
counts core/build/test-results/hostBench
counts app/build/test-results/testDebugUnitTest
gradle -PcoreOnly :core:timedBench
counts core/build/test-results/timedBench
gradle -PfastClient=real :app:compileDebugKotlin :app:verifyReleaseHasNoFakeHost :app:verifyReleaseHasNoPerfMarks :app:verifyReleaseStartDex :app:verifyReleaseBaselineProfile
echo "== the presenters parse no JSON"
if grep -rn "kotlinx.serialization.json" core/src/commonMain/kotlin/dev/deepu/fast/core/present; then
  echo "the presenters still parse JSON"
  exit 1
fi
echo "gates green"

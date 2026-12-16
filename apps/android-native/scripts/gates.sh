#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
lock=${HEAVY_LOCK:-/Users/deepu/Developer/Sandbox/Scratchpad/android-native-2026-12-15/heavy.lock}
export JAVA_HOME=${GATES_JAVA_HOME:-/opt/homebrew/opt/openjdk@17}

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

gradle -PcoreOnly :core:jvmTest --rerun-tasks
counts core/build/test-results/jvmTest
gradle -PcoreOnly -Pbench=true :core:jvmTest --rerun-tasks
counts core/build/test-results/jvmTest
gradle -PcoreOnly :core:compileKotlinIosArm64 :core:compileTestKotlinIosArm64
gradle :app:testDebugUnitTest
counts app/build/test-results/testDebugUnitTest
gradle :app:compileDebugKotlin
gradle -PfastClient=real :app:compileDebugKotlin :app:verifyReleaseHasNoFakeHost :app:verifyReleaseHasNoPerfMarks
echo "== nothing names the old runtime"
stale_profile_until_unit_8=baseline-prof.txt
if grep -rnE "core\.(model|sync|store|commands|feed)\.|FastClient|RpcSession|CredentialStore|StableHash|RowHash" --exclude="$stale_profile_until_unit_8" core/src app/src baselineprofile/src fakehost/src; then
  echo "something still names the old runtime"
  exit 1
fi
if grep -rn "kotlinx.serialization.json" core/src/commonMain/kotlin/dev/deepu/fast/core/present; then
  echo "the presenters still parse JSON"
  exit 1
fi
echo "gates green"

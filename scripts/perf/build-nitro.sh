#!/usr/bin/env bash
# Release APK of apps/mobile-nitro as its CD job builds it (prepare:native, then :app:assembleRelease),
# restricted to one ABI through the Nitro UI Gradle plugin's nitroUIAbis property.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="${PERF_APK_DIR:?set PERF_APK_DIR}"
ABI="${PERF_ABI:-arm64-v8a}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
mkdir -p "$OUT"
heavy=()
[ -n "${PERF_HEAVY_LOCK:-}" ] && heavy=(lockf -k "$PERF_HEAVY_LOCK")
started=$(date +%s)
cd "$ROOT"
pnpm --filter @t3tools/mobile-nitro run prepare:native
cd apps/mobile-nitro/android
${heavy[@]+"${heavy[@]}"} ./gradlew :app:assembleRelease -PnitroUIAbis="$ABI" --no-daemon
cp "$(ls app/build/outputs/apk/release/*.apk | head -1)" "$OUT/nitro.apk"
{
  echo "app=nitro commit=$(git -C "$ROOT" rev-parse HEAD) abi=$ABI seconds=$(($(date +%s) - started))"
  echo "command=pnpm --filter @t3tools/mobile-nitro run prepare:native && ./gradlew :app:assembleRelease -PnitroUIAbis=$ABI"
  sed -n '/buildTypes/,/^  }/p' app/build.gradle.kts
} | tee "$OUT/build-info-nitro.txt"

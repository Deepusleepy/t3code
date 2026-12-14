#!/usr/bin/env bash
# Release APK of apps/mobile as the production profile builds it (APP_VARIANT=production, R8, Hermes
# bytecode) plus EXPO_PUBLIC_T3_PERF_LAB=1, which lets a pairing link connect without taps.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="${PERF_APK_DIR:?set PERF_APK_DIR}"
ABI="${PERF_ABI:-arm64-v8a}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export APP_VARIANT=production EXPO_NO_GIT_STATUS=1 EXPO_PUBLIC_T3_PERF_LAB=1 NODE_ENV=production
mkdir -p "$OUT"
heavy=()
[ -n "${PERF_HEAVY_LOCK:-}" ] && heavy=(lockf -k "$PERF_HEAVY_LOCK")
started=$(date +%s)
cd "$ROOT/apps/mobile"
pnpm exec expo prebuild --clean --platform android
cd android
${heavy[@]+"${heavy[@]}"} ./gradlew app:assembleRelease -PreactNativeArchitectures="$ABI" \
  -x lintVitalAnalyzeRelease -x lintVitalRelease --no-daemon
cp "$(ls app/build/outputs/apk/release/*.apk | head -1)" "$OUT/mobile.apk"
{
  echo "app=mobile commit=$(git -C "$ROOT" rev-parse HEAD) abi=$ABI seconds=$(($(date +%s) - started))"
  echo "command=APP_VARIANT=production EXPO_PUBLIC_T3_PERF_LAB=1 expo prebuild --clean --platform android && ./gradlew app:assembleRelease -PreactNativeArchitectures=$ABI"
  grep -iE "minify|shrink|hermes|newArch|architectures" gradle.properties || true
} | tee "$OUT/build-info-mobile.txt"

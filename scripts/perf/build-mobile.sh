#!/usr/bin/env bash
# Perf lab: apps/mobile release APK for the x86_64 emulator, built like the production profile
# (APP_VARIANT=production, Gradle assembleRelease with the project's own R8/minify settings, Hermes
# bytecode) plus EXPO_PUBLIC_T3_PERF_LAB=1, which compiles in the logcat markers and pairing links
# (apps/mobile/src/features/development/perf-lab-entry.ts). Signed with the debug keystore that
# Expo's prebuild template uses for release. Output: perf-apk/mobile.apk (+ build-info.txt).
set -euo pipefail
cd "$(dirname "$0")/../.."
ROOT="$PWD"
export APP_VARIANT=production
export EXPO_NO_GIT_STATUS=1
export EXPO_PUBLIC_T3_PERF_LAB=1
export T3CODE_MOBILE_UPDATES_ENABLED="${T3CODE_MOBILE_UPDATES_ENABLED:-1}"
cd apps/mobile
pnpm exec expo prebuild --clean --platform android
{
  echo "== gradle.properties (minify / R8 related)"
  grep -iE "minify|proguard|shrink|hermes|newArch|architectures" android/gradle.properties || true
  echo "== app/build.gradle release block"
  sed -n '/buildTypes/,/^    }/p' android/app/build.gradle || true
} | tee "$ROOT/perf-mobile-build-info.txt"
cd android
./gradlew app:assembleRelease \
  -PreactNativeArchitectures=x86_64 \
  -x lintVitalAnalyzeRelease -x lintVitalRelease \
  --no-daemon
mkdir -p "$ROOT/perf-apk"
apk="$(ls app/build/outputs/apk/release/*.apk | head -1)"
cp "$apk" "$ROOT/perf-apk/mobile.apk"
cp "$ROOT/perf-mobile-build-info.txt" "$ROOT/perf-apk/build-info-mobile.txt"
ls -l "$ROOT/perf-apk"
ccache --show-stats || true

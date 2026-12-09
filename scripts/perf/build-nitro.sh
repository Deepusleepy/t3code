#!/usr/bin/env bash
# Perf lab: apps/mobile-nitro release APK for the x86_64 emulator, built as mobile-nitro-cd.yml's
# Android job does (prepare:native, then :app:assembleRelease), restricted to x86_64 through the
# Nitro UI Gradle plugin's nitroUIAbis property. The app's release build type has no minify, so R8
# is off. Output: perf-apk/nitro.apk (+ build-info-nitro.txt).
set -euo pipefail
cd "$(dirname "$0")/../.."
ROOT="$PWD"
vp run --filter @t3tools/mobile-nitro prepare:native
cd apps/mobile-nitro/android
{
  echo "== app/build.gradle.kts buildTypes"
  sed -n '/buildTypes/,/^  }/p' app/build.gradle.kts
} | tee "$ROOT/perf-apk-build-info-nitro.txt"
./gradlew :app:assembleRelease -PnitroUIAbis=x86_64 --no-daemon
mkdir -p "$ROOT/perf-apk"
apk="$(ls app/build/outputs/apk/release/*.apk | head -1)"
cp "$apk" "$ROOT/perf-apk/nitro.apk"
cp "$ROOT/perf-apk-build-info-nitro.txt" "$ROOT/perf-apk/build-info-nitro.txt"
ls -l "$ROOT/perf-apk"
ccache --show-stats || true

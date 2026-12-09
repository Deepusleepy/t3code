#!/usr/bin/env bash
# Perf lab: runs inside reactivecircus/android-emulator-runner. For each APK in perf-apks/, starts a
# fresh seeded server (env.ts), benchmarks the app (bench.ts), then writes perf-results/results.md.
set -uo pipefail
cd "$(dirname "$0")/../.."
ROOT="$PWD"
RESULTS="$ROOT/perf-results"
mkdir -p "$RESULTS"

adb wait-for-device
adb shell settings put system screen_off_timeout 2147483647
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard || true
# A busy runner makes Pixel Launcher ANR; its "isn't responding" dialog then covers the app under test
# (run 48229312013). hide_error_dialogs stops ANR/crash dialogs; bench.ts also records the focused
# window with every sample. Set before the display override, whose config change re-reads it.
adb shell settings put global hide_error_dialogs 1
# swiftshader renders every pixel on the runner's CPUs; 1440x3120 saturates it (run 48222403539: every
# frame janky in both apps). 1080x2340 at 420 dpi keeps pixel_7_pro's 411x891 dp layout with 56% of
# the pixels. Set PERF_WM_SIZE=native to keep the AVD's own size.
if [ "${PERF_WM_SIZE:-1080x2340}" != native ]; then
  adb shell wm size "${PERF_WM_SIZE:-1080x2340}"
  adb shell wm density "${PERF_WM_DENSITY:-420}"
fi
# Let post-boot work (package scans, dexopt) settle before any timing.
sleep 45

{
  echo "{"
  echo "  \"runner\": \"$(uname -srm), $(nproc) vCPU, $(free -g | awk '/Mem:/{print $2}') GB RAM\","
  echo "  \"runId\": \"${GITHUB_RUN_ID:-local}\","
  echo "  \"sha\": \"${GITHUB_SHA:-local}\","
  echo "  \"emulator\": \"$(adb shell getprop ro.product.model | tr -d '\r') API $(adb shell getprop ro.build.version.sdk | tr -d '\r') $(adb shell getprop ro.product.cpu.abi | tr -d '\r'), $(adb shell wm size | tr -d '\r' | tr '\n' ' '), $(adb shell wm density | tr -d '\r' | tr '\n' ' ')\","
  echo "  \"gpu\": \"$(adb shell getprop ro.hardware.egl | tr -d '\r') / $(adb shell getprop ro.kernel.qemu.gles | tr -d '\r')\","
  echo "  \"emulatorCores\": \"$(adb shell nproc | tr -d '\r')\","
  echo "  \"emulatorMemKb\": \"$(adb shell cat /proc/meminfo | awk '/MemTotal/{print $2}')\","
  echo "  \"refreshRate\": \"$(adb shell dumpsys display | grep -m1 -o 'fps=[0-9.]*' | tr -d '\r')\""
  echo "}"
} > "$RESULTS/meta.json"
cat "$RESULTS/meta.json"

run_app() {
  local app="$1" apk="$2"
  local out="$RESULTS/$app" base="${RUNNER_TEMP:-/tmp}/perf-env-$app"
  mkdir -p "$out"
  echo "::group::env for $app"
  node scripts/perf/env.ts --base-dir "$base" --port 3773 --control-port 7357 > "$out/env.log" 2>&1 &
  local env_pid=$!
  local ready=0
  for _ in $(seq 1 240); do
    if curl -sf http://127.0.0.1:7357/info > "$out/server-info.json" 2>/dev/null; then ready=1; break; fi
    if ! kill -0 "$env_pid" 2>/dev/null; then break; fi
    sleep 1
  done
  cat "$out/env.log"
  echo "::endgroup::"
  if [ "$ready" != 1 ]; then
    echo "env for $app never became ready"
    kill "$env_pid" 2>/dev/null || true
    return 1
  fi
  echo "::group::bench $app"
  node scripts/perf/bench.ts --app "$app" --apk "$apk" --out "$out" --only "${PERF_ONLY:-}" || echo "bench $app exited non-zero"
  echo "::endgroup::"
  curl -sf -XPOST http://127.0.0.1:7357/quit > /dev/null || kill "$env_pid" 2>/dev/null || true
  wait "$env_pid" 2>/dev/null || true
  cp "$base/server.log" "$out/server.log" 2>/dev/null || true
}

for app in ${PERF_APPS:-mobile nitro mobile-variant}; do
  apk="$(find "$ROOT/perf-apks" -name "$app.apk" | head -1)"
  if [ -z "$apk" ]; then
    echo "no APK for $app; skipping"
    continue
  fi
  run_app "$app" "$apk"
  pkg=$(case "$app" in nitro) echo com.t3tools.nitrotrial;; *) echo com.t3tools.t3code;; esac)
  adb uninstall "$pkg" > /dev/null 2>&1 || true
done

node scripts/perf/report.ts --dir "$RESULTS" --meta "$RESULTS/meta.json" > /dev/null
cat "$RESULTS/results.md"
exit 0

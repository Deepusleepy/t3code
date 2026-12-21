#!/usr/bin/env bash
# The benchmark on a USB-connected phone. `adb reverse` lets the phone reach this Mac's seeded
# server at 127.0.0.1:PERF_PORT, so no network setup is needed. Prints the results table.
#
#   PERF_APK_DIR=DIR scripts/perf/phone-run.sh
#
# PERF_SERIAL picks a device (default: the first non-emulator device). PERF_APPS lists registry
# names (default "rn nitro native"); an app whose APK is missing is skipped and reported.
# A package installed from a store is never uninstalled unless PERF_REPLACE_INSTALLED=1.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
APK_DIR="${PERF_APK_DIR:?set PERF_APK_DIR to the folder holding mobile.apk, nitro.apk, native.apk}"
SERIAL="${PERF_SERIAL:-$(adb devices | awk 'NR > 1 && $2 == "device" && $1 !~ /^emulator-/ { print $1; exit }')}"
if [ -z "$SERIAL" ]; then
  echo "No USB device. Plug the phone in, enable USB debugging, accept the prompt, then rerun." >&2
  adb devices >&2
  exit 1
fi
OUT="${PERF_OUT:-$HOME/Developer/Sandbox/Scratchpad/phone-run-$(date +%Y%m%d-%H%M)}"
SERVER_DIR="${PERF_SERVER_DIR:-$OUT/server}"
PORT="${PERF_PORT:-47731}"
CONTROL_PORT="${PERF_CONTROL_PORT:-47732}"
ROUNDS="${PERF_ROUNDS:-3}"
FIRST_ROUND="${PERF_FIRST_ROUND:-1}"
read -r -a APPS <<< "${PERF_APPS:-rn nitro native}"
mkdir -p "$OUT"
echo "device $SERIAL: $(adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r'), Android $(adb -s "$SERIAL" shell getprop ro.build.version.release | tr -d '\r'); results in $OUT"

present=()
for app in "${APPS[@]}"; do
  apk="$(node -e "import('$ROOT/scripts/perf/apps.ts').then((m) => console.log(m.perfApp('$app').apk))")"
  case "$apk" in /*) ;; *) apk="$APK_DIR/$apk" ;; esac
  if [ -f "$apk" ]; then present+=("$app"); else echo "skipping $app: no APK at $apk" | tee -a "$OUT/skipped.txt"; fi
done
[ ${#present[@]} -eq 0 ] && { echo "no APKs found in $APK_DIR" >&2; exit 1; }

for round in $(seq "$FIRST_ROUND" "$ROUNDS"); do
  count=${#present[@]}
  for i in $(seq 0 $((count - 1))); do
    app="${present[$(( (i + round - 1) % count ))]}"
    dir="$OUT/round-$round/$app"
    mkdir -p "$dir"
    echo "[phone-run] round $round: $app ($(date +%H:%M:%S))"
    node "$ROOT/scripts/perf/env.ts" --base-dir "$SERVER_DIR" --port "$PORT" --control-port "$CONTROL_PORT" > "$dir/env.log" 2>&1 &
    env_pid=$!
    for _ in $(seq 1 900); do
      curl -sf "http://127.0.0.1:$CONTROL_PORT/info" > /dev/null 2>&1 && break
      kill -0 "$env_pid" 2>/dev/null || break
      sleep 1
    done
    node "$ROOT/scripts/perf/bench.ts" --app "$app" --label "$app" --round "$round" --out "$dir" --serial "$SERIAL" \
      --apk-dir "$APK_DIR" --server-port "$PORT" --control-port "$CONTROL_PORT" \
      --compile-mode "${PERF_COMPILE_MODE:-speed-profile}" \
      ${PERF_ONLY:+--only "$PERF_ONLY"} ${PERF_COLD_REPS:+--cold-reps "$PERF_COLD_REPS"} \
      ${PERF_OPEN_REPS:+--open-reps "$PERF_OPEN_REPS"} || echo "bench $app round $round exited non-zero"
    curl -sf -XPOST "http://127.0.0.1:$CONTROL_PORT/quit" > /dev/null 2>&1 || kill "$env_pid" 2>/dev/null
    wait "$env_pid" 2>/dev/null
  done
done
node "$ROOT/scripts/perf/report.ts" --dir "$OUT" --target phone

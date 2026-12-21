#!/usr/bin/env bash
# Full benchmark on a local headless emulator: PERF_ROUNDS rounds, app order rotated per round.
# A name listed twice in PERF_APPS is measured twice per round (A/A noise floor).
# PERF_FIRST_ROUND resumes a run. Each (round, app) chunk boots the emulator, runs bench.ts,
# and shuts it down while holding PERF_HEAVY_LOCK, so other heavy work can run between chunks.
#
#   PERF_OUT=DIR PERF_APK_DIR=DIR scripts/perf/run.sh
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
OUT="${PERF_OUT:?set PERF_OUT}"
APK_DIR="${PERF_APK_DIR:?set PERF_APK_DIR}"
SERVER_DIR="${PERF_SERVER_DIR:-$OUT/server}"
AVD="${PERF_AVD:-t3_op13r_api36}"
EMU_PORT="${PERF_EMULATOR_PORT:-5580}"
SERIAL="emulator-$EMU_PORT"
PORT="${PERF_PORT:-47731}"
CONTROL_PORT="${PERF_CONTROL_PORT:-47732}"
ROUNDS="${PERF_ROUNDS:-3}"
FIRST_ROUND="${PERF_FIRST_ROUND:-1}"
read -r -a APPS <<< "${PERF_APPS:-rn nitro nitro}"
mkdir -p "$OUT"

chunk() {
  local app="$1" label="$2" round="$3" dir="$4"
  mkdir -p "$dir"
  node "$ROOT/scripts/perf/env.ts" --base-dir "$SERVER_DIR" --port "$PORT" --control-port "$CONTROL_PORT" > "$dir/env.log" 2>&1 &
  env_pid=$!
  emulator -avd "$AVD" -port "$EMU_PORT" -no-window -no-audio -no-boot-anim -no-snapshot -gpu host \
    > "$dir/emulator.log" 2>&1 &
  emu_pid=$!
  trap 'adb -s "$SERIAL" emu kill > /dev/null 2>&1; kill "$emu_pid" "$env_pid" 2> /dev/null' EXIT INT TERM
  adb -s "$SERIAL" wait-for-device
  for _ in $(seq 1 180); do
    [ "$(adb -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break
    sleep 1
  done
  for _ in $(seq 1 600); do
    curl -sf "http://127.0.0.1:$CONTROL_PORT/info" > /dev/null 2>&1 && break
    kill -0 "$env_pid" 2>/dev/null || break
    sleep 1
  done
  sleep "${PERF_SETTLE_SECONDS:-45}"
  node "$ROOT/scripts/perf/bench.ts" --app "$app" --label "$label" --round "$round" --out "$dir" \
    --serial "$SERIAL" --apk-dir "$APK_DIR" --server-port "$PORT" --control-port "$CONTROL_PORT" \
    --compile-mode "${PERF_COMPILE_MODE:-speed-profile}" \
    ${PERF_ONLY:+--only "$PERF_ONLY"} ${PERF_COLD_REPS:+--cold-reps "$PERF_COLD_REPS"} \
    ${PERF_OPEN_REPS:+--open-reps "$PERF_OPEN_REPS"} || echo "bench $label round $round exited non-zero"
  adb -s "$SERIAL" emu kill > /dev/null 2>&1
  for _ in $(seq 1 60); do kill -0 "$emu_pid" 2>/dev/null || break; sleep 1; done
  kill "$emu_pid" 2>/dev/null
  curl -sf -XPOST "http://127.0.0.1:$CONTROL_PORT/quit" > /dev/null 2>&1 || kill "$env_pid" 2>/dev/null
  wait "$env_pid" 2>/dev/null
  trap - EXIT INT TERM
}

if [ "${1:-}" = "--chunk" ]; then
  shift
  chunk "$@"
  exit 0
fi

for round in $(seq "$FIRST_ROUND" "$ROUNDS"); do
  count=${#APPS[@]}
  shift_by=$(( (round - 1) % count ))
  seen=" "
  for i in $(seq 0 $((count - 1))); do
    app="${APPS[$(( (i + shift_by) % count ))]}"
    label="$app"
    case "$seen" in *" $app "*) label="$app-b" ;; esac
    seen="$seen$app "
    dir="$OUT/round-$round/$label"
    echo "[run] round $round: $label ($(date +%H:%M:%S))"
    if [ -n "${PERF_HEAVY_LOCK:-}" ]; then
      lockf -k "$PERF_HEAVY_LOCK" "$0" --chunk "$app" "$label" "$round" "$dir"
    else
      chunk "$app" "$label" "$round" "$dir"
    fi
  done
done
node "$ROOT/scripts/perf/report.ts" --dir "$OUT" --target emulator

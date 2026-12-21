#!/usr/bin/env bash
# 3-round alternating base-versus-candidate runner (base, cand; cand, base; base, cand) for
# unit 8 (rows 8 to 12). Stages both APKs with SHA-256 manifest, runs emulator (row 12) or
# phone (rows 8 to 11), and prints the thresholded gate report.
#
#   scripts/perf/ab-run.sh --target emulator --base BASE.apk --candidate CAND.apk --out DIR
#   scripts/perf/ab-run.sh --target phone    --base BASE.apk --candidate CAND.apk --out DIR
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TARGET=""
BASE_APK=""
CAND_APK=""
OUT=""
ROUNDS="${PERF_ROUNDS:-3}"
FIRST_ROUND="${PERF_FIRST_ROUND:-1}"
ONLY="${PERF_ONLY:-}"
COMPILE_MODE="${PERF_COMPILE_MODE:-speed-profile}"

usage() {
  cat >&2 <<'EOF'
Usage: scripts/perf/ab-run.sh --target <emulator|phone> --base <apk> --candidate <apk> --out <dir> [--rounds N] [--first-round N] [--only list] [--compile-mode speed-profile|speed|verify]
EOF
  exit 2
}

while [ $# -gt 0 ]; do
  case "$1" in
    --target) TARGET="${2:-}"; shift 2 ;;
    --base) BASE_APK="${2:-}"; shift 2 ;;
    --candidate) CAND_APK="${2:-}"; shift 2 ;;
    --out) OUT="${2:-}"; shift 2 ;;
    --rounds) ROUNDS="${2:-}"; shift 2 ;;
    --first-round) FIRST_ROUND="${2:-}"; shift 2 ;;
    --only) ONLY="${2:-}"; shift 2 ;;
    --compile-mode) COMPILE_MODE="${2:-}"; shift 2 ;;
    -h|--help) usage ;;
    *) echo "unknown argument: $1" >&2; usage ;;
  esac
done

[ "$TARGET" = "emulator" ] || [ "$TARGET" = "phone" ] || { echo "--target must be emulator or phone" >&2; usage; }
[ -f "$BASE_APK" ] || { echo "base APK not found: $BASE_APK" >&2; exit 1; }
[ -f "$CAND_APK" ] || { echo "candidate APK not found: $CAND_APK" >&2; exit 1; }
[ -n "$OUT" ] || { echo "--out is required" >&2; usage; }
if [ "$ROUNDS" -lt 3 ]; then
  echo "warning: design gate requires >= 3 rounds per side; running $ROUNDS" >&2
fi

mkdir -p "$OUT/apks"
BASE_ABS="$(cd "$(dirname "$BASE_APK")" && pwd)/$(basename "$BASE_APK")"
CAND_ABS="$(cd "$(dirname "$CAND_APK")" && pwd)/$(basename "$CAND_APK")"
cp -f "$BASE_ABS" "$OUT/apks/native-base.apk"
cp -f "$CAND_ABS" "$OUT/apks/native-candidate.apk"

BASE_SHA="$(shasum -a 256 "$OUT/apks/native-base.apk" | awk '{print $1}')"
CAND_SHA="$(shasum -a 256 "$OUT/apks/native-candidate.apk" | awk '{print $1}')"
BASE_BYTES="$(wc -c < "$OUT/apks/native-base.apk" | tr -d ' ')"
CAND_BYTES="$(wc -c < "$OUT/apks/native-candidate.apk" | tr -d ' ')"

cat > "$OUT/ab-manifest.json" <<EOF
{
  "target": "$TARGET",
  "compileMode": "$COMPILE_MODE",
  "rounds": $ROUNDS,
  "firstRound": $FIRST_ROUND,
  "startedAt": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "base": {
    "source": "$BASE_ABS",
    "staged": "$OUT/apks/native-base.apk",
    "bytes": $BASE_BYTES,
    "sha256": "$BASE_SHA"
  },
  "candidate": {
    "source": "$CAND_ABS",
    "staged": "$OUT/apks/native-candidate.apk",
    "bytes": $CAND_BYTES,
    "sha256": "$CAND_SHA"
  }
}
EOF

echo "[ab-run] target=$TARGET compile=$COMPILE_MODE rounds=$ROUNDS (order: r1 base->cand, r2 cand->base, r3 base->cand)"
echo "[ab-run] base:      $BASE_ABS ($BASE_BYTES B, sha256=${BASE_SHA:0:12})"
echo "[ab-run] candidate: $CAND_ABS ($CAND_BYTES B, sha256=${CAND_SHA:0:12})"

export PERF_APK_DIR="$OUT/apks"
export PERF_OUT="$OUT"
export PERF_APPS="native-base native-candidate"
export PERF_ROUNDS="$ROUNDS"
export PERF_FIRST_ROUND="$FIRST_ROUND"
export PERF_COMPILE_MODE="$COMPILE_MODE"

if [ "$TARGET" = "emulator" ]; then
  export PERF_ONLY="${ONLY:-cold,live,first,cached,killed,touch,stale}"
  "$ROOT/scripts/perf/run.sh"
else
  if [ -n "$ONLY" ]; then
    export PERF_ONLY="$ONLY"
  else
    unset PERF_ONLY || true
  fi
  if [ -z "${PERF_RECORDER:-}" ]; then
    DEFAULT_SCRCPY="$HOME/Developer/Sandbox/Scratchpad/android-native-2026-12-15/tools/scrcpy/scrcpy-server-v5.1"
    if [ -n "${PERF_SCRCPY_SERVER:-}" ] || [ -f "$DEFAULT_SCRCPY" ]; then
      export PERF_RECORDER="scrcpy"
      export PERF_SCRCPY_SERVER="${PERF_SCRCPY_SERVER:-$DEFAULT_SCRCPY}"
    fi
  fi
  "$ROOT/scripts/perf/phone-run.sh"
fi

node "$ROOT/scripts/perf/report.ts" \
  --dir "$OUT" \
  --base native-base \
  --candidate native-candidate \
  --target "$TARGET"

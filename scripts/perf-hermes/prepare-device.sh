#!/bin/bash
# Builds data + bundles and compiles every benchmark to .hbc (hermesc -O) into $OUT/device/,
# with run-device.sh, for running with a hermes CLI on an Android device/emulator.
# Usage: prepare-device.sh <hermesc> <out-dir>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
HC=$1; OUT=$2
mkdir -p "$OUT/data" "$OUT/device" "$OUT/src"
node "$HERE/build.mjs" "$HERE/genData.ts" "$OUT/genData.mjs" node
node "$OUT/genData.mjs" "$OUT/data"
node "$HERE/build.mjs" "$HERE/genShell.ts" "$OUT/genShell.mjs" node
node "$OUT/genShell.mjs" "$OUT/data" 200
for b in benchThreadCache benchMarkdown benchBoot; do node "$HERE/build.mjs" "$HERE/$b.ts" "$OUT/$b.js" hermes 2>/dev/null; done
for size in 50 400 3000lean 3000; do
  for op in decodeFull jsonParseFull decodeWindow80 perRowLast80 perRowLast80ParseOnly; do
    (cat "$OUT/data/thread-$size.data.js"; echo "globalThis.__PERF_OP=\"$op\";"; cat "$OUT/benchThreadCache.js") > "$OUT/src/tc__${size}__${op}.js"
  done
done
for spec in threadFeed:agent noFileEmbeds:agent memoTail:agent skipJs:agent threadFeed:prose memoTail:prose; do
  v=${spec%%:*}; c=${spec##*:}
  (cat "$OUT/data/markdown.data.js"; echo "globalThis.__PERF_VARIANT=\"$v\"; globalThis.__PERF_CONTENT=\"$c\";"; cat "$OUT/benchMarkdown.js") > "$OUT/src/md__${v}__${c}.js"
done
# intlStub.js installs only where Intl is missing (the Android CLI); it runs before __T0.
(cat "$HERE/intlStub.js"; cat "$OUT/data/shell-200.data.js"; echo 'globalThis.__T0 = (typeof __hrnow==="function"?__hrnow():performance.now());'; cat "$OUT/benchBoot.js") > "$OUT/src/boot__shell200.js"
for js in "$OUT"/src/*.js; do
  n=$(basename "${js%.js}")
  "$HC" -O -w -emit-binary -out "$OUT/device/$n.hbc" "$js"
done
# Startup: the app's release bundle (expo export, if present) loaded by startupPrelude.js.
APP_HBC=$(ls "$OUT"/expo-export/_expo/static/js/android/*.hbc 2>/dev/null | head -1 || true)
if [[ -n "$APP_HBC" && -f "$OUT/expo-config.json" ]]; then
  cp "$APP_HBC" "$OUT/device/app.hbc"
  for where in device:/data/local/tmp/perf/app.hbc host:$APP_HBC; do
    w=${where%%:*}; p=${where#*:}
    (cat "$HERE/intlStub.js"; echo "globalThis.__BUNDLE_PATH=\"$p\"; globalThis.__EXPO_CONFIG=$(cat "$OUT/expo-config.json"); globalThis.__APPREGISTRY_ID=${APPREGISTRY_ID:-347};"; cat "$HERE/startupPrelude.js") > "$OUT/startup-$w.js"
    "$HC" -O -w -emit-binary -out "$OUT/startup__$w.hbc" "$OUT/startup-$w.js"
  done
  mv "$OUT/startup__device.hbc" "$OUT/device/startup__app.hbc"
fi
cp "$HERE/run-device.sh" "$OUT/device/"
ls -la "$OUT/device"

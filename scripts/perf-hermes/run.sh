#!/bin/bash
# Runs every benchmark in hermes (bytecode, hermesc -O), node --jitless and node.
# Usage: run.sh [threadCache|markdown|mdStages|startup|boot|intlStub|all]
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${PERF_OUT:-/root/work/perf-out}
H=${HERMES_BIN:-/root/work/hermes/build/bin}
RES=$HERE/results
mkdir -p "$OUT/run" "$RES"
HFLAGS="-Xmicrotask-queue -Xes6-proxy"
what=${1:-all}

build() {
  node "$HERE/build.mjs" "$HERE/$1.ts" "$OUT/$1.js" hermes 2>/dev/null
}
# run_js <label> <engine> <js-file>: prints engine output lines prefixed with JSON {engine,label}.
run_js() {
  local label=$1 engine=$2 js=$3
  case $engine in
    hermes)
      "$H/hermesc" -O -w -emit-binary -out "${js%.js}.hbc" "$js"
      "$H/hermes" $HFLAGS "${js%.js}.hbc" ;;
    node-jitless) node --jitless "$js" ;;
    node) node "$js" ;;
  esac | while IFS= read -r line; do echo "{\"engine\":\"$engine\",\"label\":\"$label\"} $line"; done
}

if [[ $what == threadCache || $what == all ]]; then
  build benchThreadCache
  : > "$RES/threadCache.txt"
  for engine in hermes node-jitless node; do
    for size in 50 400 3000lean 3000; do
      for op in decodeFull jsonParseFull decodeWindow80 perRowLast80 perRowLast80ParseOnly; do
        js=$OUT/run/tc-$engine-$size-$op.js
        (cat "$OUT/data/thread-$size.data.js"; echo "globalThis.__PERF_OP=\"$op\";"; cat "$OUT/benchThreadCache.js") > "$js"
        run_js "$size/$op" $engine "$js" | tee -a "$RES/threadCache.txt" | cut -c1-200
      done
    done
  done
fi

if [[ $what == markdown || $what == all ]]; then
  build benchMarkdown
  : > "$RES/markdown.txt"
  for engine in hermes node-jitless node; do
    for spec in threadFeed:agent noFileEmbeds:agent memoTail:agent skipJs:agent threadFeed:prose memoTail:prose; do
      variant=${spec%%:*}; content=${spec##*:}
      js=$OUT/run/md-$engine-$variant-$content.js
      (cat "$OUT/data/markdown.data.js"; echo "globalThis.__PERF_VARIANT=\"$variant\"; globalThis.__PERF_CONTENT=\"$content\";"; cat "$OUT/benchMarkdown.js") > "$js"
      run_js "$variant/$content" $engine "$js" | tee -a "$RES/markdown.txt" | cut -c1-200
    done
  done
fi

if [[ $what == boot || $what == all ]]; then
  build benchBoot
  : > "$RES/boot.txt"
  for engine in hermes node-jitless node; do
    js=$OUT/run/boot-$engine.js
    (cat "$OUT/data/shell-200.data.js"; echo 'globalThis.__T0 = (typeof __hrnow==="function"?__hrnow():performance.now());'; cat "$OUT/benchBoot.js") > "$js"
    [[ $engine == hermes ]] && "$H/hermesc" -O -w -emit-binary -out "${js%.js}.hbc" "$js"
    for i in $(seq 1 21); do
      case $engine in
        hermes) "$H/hermes" $HFLAGS "${js%.js}.hbc" ;;
        node-jitless) node --jitless "$js" ;;
        node) node "$js" ;;
      esac | sed "s/^/{\"engine\":\"$engine\",\"label\":\"run$i\"} /" | tee -a "$RES/boot.txt" | cut -c1-200
    done
  done
fi

# Host check of the Intl stand-in the Android CLI needs (intlStub.js forced on): boot and startup.
if [[ $what == intlStub || $what == all ]]; then
  HBC=$(ls $OUT/expo-export/_expo/static/js/android/*.hbc)
  (echo 'globalThis.__FORCE_INTL_STUB=true;'; cat "$HERE/intlStub.js"; cat "$OUT/data/shell-200.data.js"; echo 'globalThis.__T0 = (typeof __hrnow==="function"?__hrnow():performance.now());'; cat "$OUT/benchBoot.js") > "$OUT/run/boot-intlstub.js"
  (echo 'globalThis.__FORCE_INTL_STUB=true;'; cat "$HERE/intlStub.js"; echo "globalThis.__BUNDLE_PATH=\"$HBC\"; globalThis.__EXPO_CONFIG=$(cat $OUT/expo-config.json); globalThis.__APPREGISTRY_ID=347;"; cat "$HERE/startupPrelude.js") > "$OUT/run/startup-intlstub.js"
  for n in boot-intlstub startup-intlstub; do "$H/hermesc" -O -w -emit-binary -out "$OUT/run/$n.hbc" "$OUT/run/$n.js"; done
  for i in $(seq 1 21); do
    "$H/hermes" $HFLAGS "$OUT/run/boot-intlstub.hbc" | sed "s/^/{\"engine\":\"hermes\",\"label\":\"intlStub\/run$i\"} /" | tee -a "$RES/boot.txt" | cut -c1-200
  done
  for i in $(seq 1 21); do
    "$H/hermes" -Xhermes-internal-test-methods $HFLAGS "$OUT/run/startup-intlstub.hbc" | sed "s/^/{\"engine\":\"hermes\",\"label\":\"expo-export-intlStub\/run$i\"} /" | tee -a "$RES/startup.txt" | cut -c1-200
  done
fi

if [[ $what == startup || $what == all ]]; then
  : > "$RES/startup.txt"
  for spec in "expo-export:$(ls $OUT/expo-export/_expo/static/js/android/*.hbc)" "minified-js-hermesc-O:$OUT/run/app-minified.hbc"; do
    label=${spec%%:*}; hbc=${spec#*:}
    (echo "globalThis.__BUNDLE_PATH=\"$hbc\"; globalThis.__EXPO_CONFIG=$(cat $OUT/expo-config.json); globalThis.__APPREGISTRY_ID=347;"; cat "$HERE/startupPrelude.js") > "$OUT/run/startup-$label.js"
    "$H/hermesc" -O -w -emit-binary -out "$OUT/run/startup-$label.hbc" "$OUT/run/startup-$label.js"
    for i in $(seq 1 21); do
      "$H/hermes" -Xhermes-internal-test-methods $HFLAGS "$OUT/run/startup-$label.hbc" | sed "s/^/{\"engine\":\"hermes\",\"label\":\"$label\/run$i\"} /" | tee -a "$RES/startup.txt" | cut -c1-200
    done
  done  # node / node --jitless references: same prelude, minified JS bundle via vm.runInThisContext.
  js=$(ls $OUT/expo-export-js/_expo/static/js/android/*.js)
  for engine in node-jitless node; do
    flag=; [[ $engine == node-jitless ]] && flag=--jitless
    for i in $(seq 1 21); do
      node $flag "$HERE/startupNode.cjs" "$js" "$OUT/expo-config.json" 2>/dev/null | sed "s/^/{\"engine\":\"$engine\",\"label\":\"minified-js-vm\/run$i\"} /" | tee -a "$RES/startup.txt" | cut -c1-200
    done
  done
fi
if [[ $what == mdStages || $what == all ]]; then
  node "$HERE/build.mjs" "$HERE/benchMdStages.ts" "$OUT/benchMdStages.js" hermes 2>/dev/null
  : > "$RES/mdStages.txt"
  (cat "$OUT/data/markdown.data.js"; cat "$OUT/benchMdStages.js") > "$OUT/run/mdstages.js"
  for engine in hermes node-jitless node; do run_js mdStages $engine "$OUT/run/mdstages.js" | tee -a "$RES/mdStages.txt" | cut -c1-200; done
fi

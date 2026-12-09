#!/bin/bash
# Compile the prelude with the bundle path and run it once in the hermes CLI.
set -e
OUT=/root/work/perf-out; H=/root/work/hermes/build/bin
HBC=${1:-$(ls $OUT/expo-export/_expo/static/js/android/*.hbc)}
(echo "globalThis.__BUNDLE_PATH=\"$HBC\"; globalThis.__EXPO_CONFIG=$(cat $OUT/expo-config.json); globalThis.__APPREGISTRY_ID=${APPREGISTRY_ID:-347};"; cat "$(dirname "$0")/startupPrelude.js") > $OUT/run/startup.js
$H/hermesc -O -w -emit-binary -out $OUT/run/startup.hbc $OUT/run/startup.js
$H/hermes -Xhermes-internal-test-methods -Xmicrotask-queue -Xes6-proxy $OUT/run/startup.hbc

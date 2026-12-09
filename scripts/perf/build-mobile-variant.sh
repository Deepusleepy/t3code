#!/usr/bin/env bash
# Perf lab: apps/mobile with the cheapest fixes (scripts/perf/variant-mobile.patch), built exactly
# as build-mobile.sh builds the baseline. The patch:
#   1. Android remembers the chat on screen when the app leaves the foreground and reopens it on a
#      launcher cold start (workspace-selection-store.ts; upstream reopens only on iOS with columns).
#   2. Route screens other than Home and Thread are required on first render instead of at
#      startup (Stack.tsx, lazyScreen()).
#   3. A streaming assistant reply renders through the enriched-markdown fork's native stream
#      (createMarkdownStream + `stream` prop, md4c in native) instead of the JS remark passes per
#      chunk; the full pipeline renders once the reply ends (ThreadFeed.tsx).
# OTA updates are not exercised by the lab (no update server; expo-updates sees no update).
# Output: perf-apk/mobile-variant.apk (+ build-info-mobile-variant.txt).
set -euo pipefail
cd "$(dirname "$0")/../.."
git apply scripts/perf/variant-mobile.patch
git diff --stat
bash scripts/perf/build-mobile.sh
mv perf-apk/mobile.apk perf-apk/mobile-variant.apk
mv perf-apk/build-info-mobile.txt perf-apk/build-info-mobile-variant.txt
ls -l perf-apk

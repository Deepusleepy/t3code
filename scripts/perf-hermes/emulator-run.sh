#!/bin/bash
# Host side, inside android-emulator-runner: push hermes + .hbc files, run, print results.
set -euo pipefail
DEV=/data/local/tmp/perf
adb shell rm -rf $DEV
adb shell mkdir -p $DEV
adb push "$1/device/." $DEV/ > /dev/null
adb push "$2" $DEV/hermes > /dev/null
adb shell chmod 755 $DEV/hermes $DEV/run-device.sh
adb shell sh $DEV/run-device.sh | tee "$1/emulator-results.txt"

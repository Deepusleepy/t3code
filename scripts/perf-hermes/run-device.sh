#!/system/bin/sh
# Runs on the device: every .hbc once (thread cache, markdown) or 21 times (boot), in the hermes CLI.
cd "$(dirname "$0")"
F="-Xmicrotask-queue -Xes6-proxy"
echo "DEVICE $(getprop ro.product.model) abi=$(getprop ro.product.cpu.abi) sdk=$(getprop ro.build.version.sdk)"
grep -m1 "model name" /proc/cpuinfo
echo "LOAD start $(cat /proc/loadavg)"
# A freshly booted emulator does minutes of background work (load avg ~30 on 4 cores in run
# 48223908225): wait until the 1-minute load average is below 1.5, at most 15 minutes.
w=0
while ! awk '{exit !($1 < 1.5)}' /proc/loadavg && [ $w -lt 900 ]; do sleep 10; w=$((w+10)); done
echo "SETTLE waited ${w}s LOAD $(cat /proc/loadavg)"
for f in tc__*.hbc md__*.hbc; do
  echo "LOAD $f $(cat /proc/loadavg)"
  ./hermes $F "$f" 2>&1 | sed "s/^/{\"engine\":\"hermes-android-emulator\",\"label\":\"$f\"} /"
done
i=1
while [ $i -le 21 ]; do
  ./hermes $F boot__shell200.hbc 2>&1 | sed "s/^/{\"engine\":\"hermes-android-emulator\",\"label\":\"boot\/run$i\"} /"
  i=$((i+1))
done
echo "LOAD after-boot $(cat /proc/loadavg)"
if [ -f startup__app.hbc ] && [ -f app.hbc ]; then
  i=1
  while [ $i -le 21 ]; do
    ./hermes -Xhermes-internal-test-methods $F startup__app.hbc 2>&1 | sed "s/^/{\"engine\":\"hermes-android-emulator\",\"label\":\"startup\/run$i\"} /"
    i=$((i+1))
  done
fi
echo "LOAD end $(cat /proc/loadavg)"
echo DEVICE_DONE

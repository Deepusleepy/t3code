#!/system/bin/sh
# Runs on the device: every .hbc once (thread cache, markdown) or 21 times (boot), in the hermes CLI.
cd "$(dirname "$0")"
F="-Xmicrotask-queue -Xes6-proxy"
echo "DEVICE $(getprop ro.product.model) abi=$(getprop ro.product.cpu.abi) sdk=$(getprop ro.build.version.sdk)"
grep -m1 "model name" /proc/cpuinfo
for f in tc__*.hbc md__*.hbc; do
  ./hermes $F "$f" 2>&1 | sed "s/^/{\"engine\":\"hermes-android-emulator\",\"label\":\"$f\"} /"
done
i=1
while [ $i -le 21 ]; do
  ./hermes $F boot__shell200.hbc 2>&1 | sed "s/^/{\"engine\":\"hermes-android-emulator\",\"label\":\"boot\/run$i\"} /"
  i=$((i+1))
done
echo DEVICE_DONE

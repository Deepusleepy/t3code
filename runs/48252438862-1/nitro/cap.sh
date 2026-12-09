#!/system/bin/sh
rm -rf /data/local/tmp/perfcap; mkdir -p /data/local/tmp/perfcap
end=$(( $(date +%s) + $1 ))
touch /data/local/tmp/perfcap/.ready
while [ "$(date +%s)" -lt "$end" ]; do
  t=$(date +%s%N)
  screencap | dd bs=4320 skip=328 count=1544 of=/data/local/tmp/perfcap/$t.raw 2>/dev/null
done
touch /data/local/tmp/perfcap/.done

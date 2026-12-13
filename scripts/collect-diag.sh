#!/system/bin/sh
# Collect stability diagnostics for the "screen won't wake after long lock" issue.
OUT=/data/local/tmp/diag
rm -rf $OUT; mkdir -p $OUT

echo "== uptime/props ==" > $OUT/summary.txt
uptime >> $OUT/summary.txt 2>&1
getprop sys.boot.reason >> $OUT/summary.txt 2>&1
getprop ro.boot.bootreason >> $OUT/summary.txt 2>&1
getprop persist.sys.boot.reason >> $OUT/summary.txt 2>&1
cat /proc/version >> $OUT/summary.txt 2>&1

echo "== suspend stats ==" >> $OUT/summary.txt
cat /sys/power/suspend_stats/success 2>/dev/null >> $OUT/summary.txt
for f in /sys/power/suspend_stats/*; do echo "$f=$(cat $f 2>/dev/null)" >> $OUT/summary.txt; done

echo "== wakeup sources ==" >> $OUT/summary.txt
cat /sys/kernel/debug/wakeup_sources 2>/dev/null | head -n 40 >> $OUT/summary.txt
cat /d/wakeup_sources 2>/dev/null | head -n 40 >> $OUT/summary.txt

echo "== pstore ==" >> $OUT/summary.txt
ls -l /sys/fs/pstore/ 2>/dev/null >> $OUT/summary.txt

# kernel log
dmesg > $OUT/dmesg.txt 2>&1
cat /sys/fs/pstore/console-ramoops* > $OUT/pstore-console.txt 2>/dev/null
cat /sys/fs/pstore/dmesg-ramoops* > $OUT/pstore-dmesg.txt 2>/dev/null

# all logcat buffers
logcat -b all -d -v threadtime > $OUT/logcat-all.txt 2>&1
logcat -b events -d -v threadtime > $OUT/logcat-events.txt 2>&1
logcat -b crash -d > $OUT/logcat-crash.txt 2>&1

# dropbox index
ls -l /data/system/dropbox > $OUT/dropbox-list.txt 2>&1
for f in /data/system/dropbox/system_server_watchdog* /data/system/dropbox/system_server_crash* \
         /data/system/dropbox/SYSTEM_TOMBSTONE* /data/system/dropbox/SYSTEM_LAST_KMSG* \
         /data/system/dropbox/data_app_crash* /data/system/dropbox/SYSTEM_RESTART*; do
  [ -f "$f" ] || continue
  b=$(basename "$f")
  case "$b" in
    *@*) continue ;;
  esac
  echo "---- $b ----" >> $OUT/dropbox.txt
  head -c 6000 "$f" >> $OUT/dropbox.txt 2>/dev/null
  echo >> $OUT/dropbox.txt
done

ls -l /data/tombstones > $OUT/tombstones-list.txt 2>&1
echo "== tombstones newest ==" > $OUT/tombstone-newest.txt
ls -t /data/tombstones/tombstone_* 2>/dev/null | head -n 2 | while read t; do
  echo "==== $t ====" >> $OUT/tombstone-newest.txt
  head -c 8000 "$t" >> $OUT/tombstone-newest.txt 2>/dev/null
done

echo "== power ==" > $OUT/power.txt
dumpsys power >> $OUT/power.txt 2>&1
echo "== display ==" > $OUT/display.txt
dumpsys display >> $OUT/display.txt 2>&1
echo "== battery ==" > $OUT/battery.txt
dumpsys battery >> $OUT/battery.txt 2>&1
dumpsys deviceidle >> $OUT/deviceidle.txt 2>&1

echo "== done ==" >> $OUT/summary.txt
ls -l $OUT

#!/system/bin/sh
echo "dfprobe post-mount $(date '+%H:%M:%S' 2>/dev/null) $(cat /data/local/tmp/dfmnt/system/etc/dfprobe.txt 2>/dev/null || echo MISSING)" >> /data/local/tmp/dfprobe.stages

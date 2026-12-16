#!/system/bin/sh
echo "dfprobe boot-completed $(date '+%H:%M:%S' 2>/dev/null)" >> /data/local/tmp/dfprobe.stages

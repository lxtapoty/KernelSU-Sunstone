# Post-install / post-reboot verification for v3.3.2-58-pre.
# Usage:  powershell -File verify_v58.ps1
# Safe: read-only. Never writes to any partition, module or app data.
#
# NOTE: every remote command is built without double quotes. PowerShell strips
# embedded double quotes when handing an argument to a native exe (adb), so a
# remote `grep -E "a|b"` would arrive as `grep -E a|b` and sh would try to run
# `b` as a command. Use `grep -e a -e b` and bare character classes instead.

$adb = 'E:\adbputty\app\adb.exe'
$dev = 'cec322d21222'
$F   = '/data/user/0/me.weishu.kernelsu/files'

function Sh([string]$cmd) { & $adb -s $dev shell $cmd 2>&1 }
function Su([string]$cmd) { & $adb -s $dev shell su -c $cmd 2>&1 }

Write-Output '=== 1. build / boot ==='
Sh 'dumpsys package me.weishu.kernelsu | grep -e versionName -e versionCode | head -2'
Sh 'cat /proc/sys/kernel/random/boot_id'
Sh 'cut -d. -f1 /proc/uptime'

Write-Output ''
Write-Output '=== 2. root channel ==='
Su 'id'
Su 'grep -c kernelsu /proc/modules'

Write-Output ''
Write-Output '=== 3. stage verdict (.ksu_stages) ==='
Su "cat $F/.ksu_stages 2>/dev/null || echo MISSING"

Write-Output ''
Write-Output '=== 4. handoff log: this boot only ==='
Su "grep -n 19-1[01]: $F/.ksuboot.log | tail -22"

Write-Output ''
Write-Output '=== 5. single late-load per boot ==='
Su "grep -c -e 'running: /data/adb/ksud late-load' $F/.ksuboot.log"
Su "grep -c 'stages done' $F/.ksuboot.log"

Write-Output ''
Write-Output '=== 6. app side: module stages decisions ==='
Sh 'logcat -d -s DFL | grep -e module -e lateload | tail -12'

Write-Output ''
Write-Output '=== 7. exploit side: deferred / patch evidence ==='
Su "grep -e stage= -e deferred $F/.exploit.log 2>/dev/null | tail -16"
Su "grep -c deferred $F/.exploit.log 2>/dev/null"

Write-Output ''
Write-Output '=== 8. bootstrap gone after handoff ==='
Su 'ls -l /sys/module/bootstrap 2>/dev/null || echo bootstrap-unloaded'
Su 'grep -c bootstrap /proc/modules'

Write-Output ''
Write-Output '=== 9. service / job ==='
Sh 'dumpsys activity services me.weishu.kernelsu | grep -e isForeground -e ServiceRecord | head -4'
Sh 'dumpsys jobscheduler | grep -A 12 me.weishu.kernelsu/.DfJobService | grep -e PERIODIC -e PERSISTED | head -3'

Write-Output ''
Write-Output '=== 10. health ==='
Su 'grep -c Z /proc/[0-9]*/stat'
Su 'ls -1 /data/adb/modules 2>/dev/null | wc -l'
Sh 'logcat -d -s DFL | grep -c -e failed -e CRITICAL'

# post-reboot-verify.ps1
# Waits for the device to come back after a reboot, then installs the pending
# DF Launcher build (if needed) and verifies the token-gated root daemon.
#
#   powershell -ExecutionPolicy Bypass -File E:\GHostlock\post-reboot-verify.ps1
#
# Optional: -TimeoutSec <n>  how long to wait for adb (default 900)
#           -SkipInstall     do not install the APK

param(
    [int]$TimeoutSec = 900,
    [switch]$SkipInstall
)

$ErrorActionPreference = 'Continue'
$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'
$apk = 'E:\GHostlock\df-launcher52.apk'

function Section($t) { Write-Host ""; Write-Host "===== $t =====" }
function Sh($cmd) { & $adb -s $serial shell $cmd 2>&1 }

Section "waiting for $serial (max ${TimeoutSec}s)"
$deadline = (Get-Date).AddSeconds($TimeoutSec)
$seen = $false
while ((Get-Date) -lt $deadline) {
    $line = (& $adb devices 2>$null) | Select-Object -Skip 1 | Where-Object { $_ -match "^\S+\s+device$" }
    if ($line) { $seen = $true; break }
    Start-Sleep -Seconds 3
}
if (-not $seen) {
    Write-Host "device did not appear; check cable, 'USB debugging', and the Allow prompt."
    exit 2
}
Write-Host "device online"

for ($i = 0; $i -lt 100; $i++) {
    if ((Sh 'getprop sys.boot_completed').Trim() -eq '1') { break }
    Start-Sleep -Seconds 3
}
Write-Host ("boot_completed=" + (Sh 'getprop sys.boot_completed').Trim())

Section 'installed build'
Sh "dumpsys package com.ghost.df | grep -E 'versionCode|versionName' | head -n 2"

if (-not $SkipInstall) {
    Section 'install pending APK'
    $sha = (Get-FileHash $apk -Algorithm SHA256).Hash
    Write-Host "apk sha256 = $sha"
    & $adb -s $serial install -r -d $apk 2>&1
    Sh "am start -n com.ghost.df/.MainActivity" | Out-Null
}

Section 'waiting for the daemon (up to 150 s)'
$rootOk = $false
for ($i = 0; $i -lt 50; $i++) {
    $out = (Sh "/data/local/tmp/doas -c 'id -u'") 2>&1 | Out-String
    if ($out -match '^\s*0\s*$') { $rootOk = $true; break }
    Start-Sleep -Seconds 3
}
if ($rootOk) { Write-Host "doas -> uid 0 OK" } else { Write-Host "doas still failing; run the app once, then re-check" }

Section 'token gate (must be empty)'
Sh "echo id | /system/bin/nc -w 3 127.0.0.1 12345"

Section 'root daemon'
Sh "ps -A -o PID,PPID,STAT,NAME,ARGS | grep -E 'dfrootd|toybox_vendor' | grep -v grep"
Sh "/data/local/tmp/doas -c 'cat /data/user/0/com.ghost.df/files/.dfst'"
Sh "/data/local/tmp/doas -c 'tail -n 20 /data/user/0/com.ghost.df/files/.dflog'"

Section 'zombies (expect 0..5)'
Sh "ps -A -o STAT | grep -c '^Z'"

Section 'stealth'
Sh "head -n 1 /proc/modules 2>&1; ls /sys/module/patcher3 2>&1"
Sh "ls /data/local/tmp | grep -E '^(su|su2|magisk|resetprop)$' || echo 'no su artefacts'"
Sh "ls -l /dev/dfm0 /dev/dfroot_cmd 2>&1"

Section 'DFL log (tail)'
& $adb -s $serial logcat -d -s DFL 2>&1 | Select-Object -Last 30 | ForEach-Object { if ($_ -is [string]) { $_ } else { $_.Line } }

Section 'scene'
Sh "/data/local/tmp/doas -c 'tail -n 20 /data/user/0/com.ghost.df/files/.dfscene.log' 2>/dev/null || echo 'no scene log'"

Write-Host ""
Write-Host "next: E:\GHostlock\verify-boot-hardening.ps1"

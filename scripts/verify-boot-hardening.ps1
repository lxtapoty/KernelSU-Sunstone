$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'

function Section($text) {
    Write-Host ""
    Write-Host "===== $text ====="
}

Section 'root channel'
& $adb -s $serial shell "/data/local/tmp/doas -c 'id; getenforce; cat /proc/self/attr/current'" 2>&1

Section 'root daemon (guardian + supervisor)'
& $adb -s $serial shell "ps -A -o PID,PPID,STAT,NAME,ARGS | grep -E 'dfrootd|toybox_vendor' | grep -v grep"
& $adb -s $serial shell "/data/local/tmp/doas -c 'cat /data/user/0/com.ghost.df/files/.dfst' 2>/dev/null"
& $adb -s $serial shell "/data/local/tmp/doas -c 'tail -n 15 /data/user/0/com.ghost.df/files/.dflog' 2>/dev/null"

Section 'zombies (should stay near 0)'
& $adb -s $serial shell "ps -A -o STAT | grep -c '^Z'"

Section 'hardening + scene log'
& $adb -s $serial logcat -d -s DFL 2>&1 | Select-String 'hardening|scene|daemon|root-ready' | Select-Object -Last 30

Section 'service / job'
& $adb -s $serial shell "dumpsys activity services com.ghost.df | grep -E 'isForeground|foregroundId' | head -n 2"
& $adb -s $serial shell "dumpsys jobscheduler | grep -A 8 'com.ghost.df/.DfJobService' | grep -E 'PERIODIC|PERSISTED' | head -n 2"

Section 'appops spot check (all expect ignore)'
foreach ($pkg in @('com.qiyi.video', 'com.youku.phone', 'com.xiaomi.market', 'com.miui.weather2')) {
    $v = (& $adb -s $serial shell "cmd appops get $pkg RUN_ANY_IN_BACKGROUND" 2>&1 | Out-String).Trim()
    Write-Host "$pkg -> $v"
}

Section 'doze whitelist (only com.ghost.df should match)'
& $adb -s $serial shell "dumpsys deviceidle whitelist | grep -E 'com.ghost.df|com.xiaomi.market|com.miui.weather2|com.miui.cloudbackup|com.xiaomi.gamecenter|com.milink.service|com.miui.greenguard'"

Section 'notification text'
& $adb -s $serial shell "dumpsys notification --noredact | grep -A 30 'pkg=com.ghost.df' | grep -E 'android.text' | head -n 2"

Section 'app log file (files/df.log)'
& $adb -s $serial shell "run-as com.ghost.df tail -n 20 files/df.log 2>/dev/null || echo 'run-as unavailable, use: adb logcat -s DFL'"

Section 'memory'
& $adb -s $serial shell "grep -E 'MemAvailable|MemFree' /proc/meminfo; ps -A | wc -l; ps -A -o STAT,NAME | grep '^Z' | wc -l"

Write-Host ""
Write-Host 'Manual triggers:'
Write-Host '  am broadcast -a com.ghost.df.action.HARDEN -n com.ghost.df/.BootReceiver'
Write-Host '  am broadcast -a com.ghost.df.action.SCENE  -n com.ghost.df/.BootReceiver'

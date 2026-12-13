$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'

$packages = @(
    'com.miui.voiceassist',
    'com.xiaomi.aiasst.service',
    'com.xiaomi.aiasst.vision',
    'com.miui.voicetrigger',
    'com.miui.voiceassistoverlay'
)

foreach ($pkg in $packages) {
    Write-Host "== restore $pkg =="
    & $adb -s $serial shell "pm install-existing --user 0 $pkg"
}

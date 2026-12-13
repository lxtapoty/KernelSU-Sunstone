$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'

$packages = @(
    'com.miui.systemAdSolution',
    'com.miui.analytics',
    'com.miui.bugreport',
    'com.miui.huanji',
    'com.miui.personalassistant',
    'com.miui.carlink',
    'com.miui.fmservice',
    'com.xiaomi.vipaccount'
)

foreach ($pkg in $packages) {
    Write-Host "== $pkg =="
    & $adb -s $serial shell "pm install-existing --user 0 $pkg"
}

# Lock-screen wallpaper was disabled instead of uninstalled.
Write-Host "== com.mfashiongallery.emag =="
& $adb -s $serial shell "pm enable --user 0 com.mfashiongallery.emag"


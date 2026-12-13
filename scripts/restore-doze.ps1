$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'

# Re-add optional packages to the Doze whitelist. Only needed when you really
# want these apps to stay out of Doze; the DF launcher removes them on purpose.
$doze = @(
    'com.xiaomi.gamecenter.sdk.service',
    'com.miui.cloudbackup',
    'com.miui.micloudsync',
    'com.miui.weather2',
    'com.miui.greenguard',
    'com.google.android.gmt',
    'video.downloader.videodownloader',
    'org.kde.kdeconnect_tp',
    'com.milink.service',
    'com.xiaomi.market'
)

foreach ($pkg in $doze) {
    & $adb -s $serial shell "dumpsys deviceidle whitelist +$pkg"
}

Write-Host 'Doze whitelist entries restored.'

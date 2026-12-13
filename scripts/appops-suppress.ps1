$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'

# Idle content/shopping/reading apps: reduce background execution.
$thirdParty = @(
    'com.qiyi.video',
    'com.qiyi.video.lite',
    'com.youku.phone',
    'com.tencent.qqmusic',
    'com.taobao.idlefish',
    'com.smzdm.client.android',
    'com.phoenix.read',
    'com.ss.android.article.news',
    'com.ss.android.article.lite',
    'com.qq.reader',
    'com.duokan.reader'
)

# Optional system apps: stop background/FGS, do not uninstall.
$system = @(
    'com.xiaomi.market',
    'com.xiaomi.gamecenter.sdk.service',
    'com.miui.weather2',
    'com.miui.greenguard',
    'com.milink.service',
    'com.milink.runtime',
    'com.xiaomi.mi_connect_service',
    'com.miui.misightservice',
    'com.android.thememanager',
    'com.miui.cloudbackup',
    'com.miui.micloudsync'
)

foreach ($pkg in ($thirdParty + $system)) {
    Write-Host "== $pkg =="
    & $adb -s $serial shell "cmd appops set $pkg RUN_ANY_IN_BACKGROUND ignore"
    & $adb -s $serial shell "cmd appops set $pkg START_FOREGROUND ignore"
}

foreach ($pkg in $thirdParty) {
    & $adb -s $serial shell "cmd appops set $pkg WAKE_LOCK ignore"
}

# Remove optional apps from the Doze whitelist (more likely to be frozen).
$dozeRemove = @(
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

foreach ($pkg in $dozeRemove) {
    & $adb -s $serial shell "dumpsys deviceidle whitelist -$pkg"
}

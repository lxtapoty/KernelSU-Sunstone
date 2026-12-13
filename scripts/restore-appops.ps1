$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'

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
    Write-Host "== restore $pkg =="
    & $adb -s $serial shell "cmd appops set $pkg RUN_ANY_IN_BACKGROUND default"
    & $adb -s $serial shell "cmd appops set $pkg START_FOREGROUND default"
}

foreach ($pkg in $thirdParty) {
    & $adb -s $serial shell "cmd appops set $pkg WAKE_LOCK default"
}

$dozeRestore = @(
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

foreach ($pkg in $dozeRestore) {
    & $adb -s $serial shell "dumpsys deviceidle whitelist +$pkg"
}

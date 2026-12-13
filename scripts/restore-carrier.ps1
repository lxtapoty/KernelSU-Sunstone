$adb = 'E:\adbputty\app\adb.exe'
$serial = 'cec322d21222'
$base = 'E:\GHostlock\carrier-backup'

if (!(Test-Path $base)) {
    throw "Backup directory not found: $base"
}

Get-ChildItem $base -Directory | ForEach-Object {
    $pkg = $_.Name
    $apks = Get-ChildItem $_.FullName -Filter *.apk | Sort-Object Name
    if ($apks.Count -eq 0) {
        Write-Host "== $pkg: no APK backup =="
        return
    }
    Write-Host "== restore $pkg ($($apks.Count) apk) =="
    if ($apks.Count -eq 1) {
        & $adb -s $serial install -r $apks[0].FullName
    } else {
        & $adb -s $serial install-multiple -r $apks.FullName
    }
}

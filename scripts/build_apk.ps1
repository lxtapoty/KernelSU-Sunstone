param(
    [string]$VersionCode = "55",
    [string]$VersionName = "3.40-ksu",
    [string]$OutApk = ""
)

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Split-Path -Parent $scriptDir
$appDir = Join-Path $repoRoot "app"
$assetsDir = Join-Path $appDir "assets"
$manifest = Join-Path $appDir "AndroidManifest.xml"

function Resolve-EnvOrFallback {
    param([string]$EnvName, [string[]]$Candidates)
    $val = [Environment]::GetEnvironmentVariable($EnvName)
    if (-not [string]::IsNullOrWhiteSpace($val)) {
        return $val
    }
    foreach ($c in $Candidates) {
        if (-not [string]::IsNullOrWhiteSpace($c) -and (Test-Path $c)) {
            return $c
        }
    }
    return $Candidates[0]
}

$androidJar = Resolve-EnvOrFallback "DF_ANDROID_JAR" @(
    (Join-Path $repoRoot "android-34\android.jar")
)
$androidTools = Resolve-EnvOrFallback "DF_BUILD_TOOLS" @(
    (Join-Path $repoRoot "android-14")
)
$jdkHome = Resolve-EnvOrFallback "DF_JAVA_HOME" @(
    $env:JAVA_HOME,
    (Join-Path $repoRoot "jdk-17.0.21.1+2")
)
$javac = if (-not [string]::IsNullOrWhiteSpace($jdkHome)) { Join-Path $jdkHome "bin\javac.exe" } else { "" }
if ([string]::IsNullOrWhiteSpace($javac) -or !(Test-Path $javac)) {
    $cmdJavac = Get-Command javac -ErrorAction SilentlyContinue
    if ($cmdJavac) { $javac = $cmdJavac.Source }
}

$keystore = Resolve-EnvOrFallback "DF_KEYSTORE" @(
    (Join-Path $repoRoot "debug.keystore")
)
$lib = Resolve-EnvOrFallback "DF_LIBDFROOT_SO" @(
    (Join-Path $repoRoot "prebuilt\libdfroot.so"),
    (Join-Path $repoRoot "dfroot-build\libdfroot.so")
)

$python = [Environment]::GetEnvironmentVariable("DF_PYTHON")
if ([string]::IsNullOrWhiteSpace($python)) {
    $cmdPy = Get-Command python3 -ErrorAction SilentlyContinue
    if (!$cmdPy) { $cmdPy = Get-Command python -ErrorAction SilentlyContinue }
    if ($cmdPy) {
        $python = $cmdPy.Source
    }
}

if ([string]::IsNullOrWhiteSpace($OutApk)) {
    $OutApk = Join-Path $repoRoot ("prebuilt\df-launcher" + $VersionCode + ".apk")
}

if (!(Test-Path $manifest)) { throw "missing manifest: $manifest" }
if (!(Test-Path $androidJar)) { throw "missing android.jar (set DF_ANDROID_JAR): $androidJar" }
if (!(Test-Path $androidTools)) { throw "missing build-tools dir (set DF_BUILD_TOOLS): $androidTools" }
if ([string]::IsNullOrWhiteSpace($javac) -or !(Test-Path $javac)) { throw "missing javac (set DF_JAVA_HOME or JAVA_HOME)" }
if (!(Test-Path $lib)) { throw "missing libdfroot.so (set DF_LIBDFROOT_SO): $lib" }
if (!(Test-Path $keystore)) { throw "missing keystore (set DF_KEYSTORE): $keystore" }
if ([string]::IsNullOrWhiteSpace($python) -or !(Test-Path $python)) { throw "missing python (set DF_PYTHON or add python to PATH)" }

# Keep the manifest version aligned without UTF-8 BOM.
$m = Get-Content $manifest -Raw
$m = $m -replace 'android:versionCode="[0-9]+"', "android:versionCode=`"$VersionCode`""
$m = $m -replace 'android:versionName="[^"]+"', "android:versionName=`"$VersionName`""
[System.IO.File]::WriteAllText($manifest, $m, (New-Object System.Text.UTF8Encoding $false))

$buildDir = Join-Path $appDir "build"
$classesDir = Join-Path $buildDir "classes"
$dexDir = Join-Path $buildDir "dexout"
Remove-Item $classesDir -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $classesDir -Force | Out-Null
$srcs = Get-ChildItem (Join-Path $appDir "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }

# javac prints its deprecation "note:" on stderr; with ErrorActionPreference=Stop
# PowerShell would abort on that harmless text, so check the exit code instead.
$savedEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
& $javac --release 8 -nowarn -encoding UTF-8 -classpath $androidJar -d $classesDir $srcs
$javacRc = $LASTEXITCODE
$ErrorActionPreference = $savedEap
if ($javacRc -ne 0) { throw "javac failed" }

if (-not [string]::IsNullOrWhiteSpace($jdkHome)) {
    $env:JAVA_HOME = $jdkHome
}
Remove-Item $dexDir -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $dexDir -Force | Out-Null
$classes = Get-ChildItem $classesDir -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& (Join-Path $androidTools "d8.bat") --lib $androidJar --min-api 31 --output $dexDir $classes
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

$unsigned = Join-Path $buildDir "df-launcher-unsigned.apk"
$aligned = Join-Path $buildDir "df-launcher-aligned.apk"
$dexFile = Join-Path $dexDir "classes.dex"

$aaptArgs = @("package", "-f", "-M", $manifest, "-I", $androidJar, "-F", $unsigned)
if (Test-Path $assetsDir) {
    $aaptArgs += @("-A", $assetsDir)
}
& (Join-Path $androidTools "aapt.exe") @aaptArgs
if ($LASTEXITCODE -ne 0) { throw "aapt failed" }

$pyInject = "import sys, zipfile; z = zipfile.ZipFile(sys.argv[1], 'a'); z.write(sys.argv[2], 'classes.dex', compress_type=zipfile.ZIP_DEFLATED); z.write(sys.argv[3], 'lib/arm64-v8a/libdfroot.so', compress_type=zipfile.ZIP_STORED); z.close()"
& $python -c $pyInject $unsigned $dexFile $lib
if ($LASTEXITCODE -ne 0) { throw "zip inject failed" }

& (Join-Path $androidTools "zipalign.exe") -p -f 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$outParent = Split-Path -Parent $OutApk
if (-not [string]::IsNullOrWhiteSpace($outParent) -and !(Test-Path $outParent)) {
    New-Item -ItemType Directory -Path $outParent -Force | Out-Null
}
// Signing credentials are not stored here. Defaults match the public Android
// debug keystore, so a fresh checkout still builds; override with
// DF_KEY_ALIAS / DF_KS_PASS / DF_KEY_PASS for a real release key.
function Resolve-EnvOrDefault {
    param([string]$EnvName, [string]$Default)
    $val = [Environment]::GetEnvironmentVariable($EnvName)
    if (-not [string]::IsNullOrWhiteSpace($val)) { return $val }
    return $Default
}

$keyAlias = Resolve-EnvOrDefault "DF_KEY_ALIAS" "androiddebugkey"
$ksPass = Resolve-EnvOrDefault "DF_KS_PASS" "android"
$keyPass = Resolve-EnvOrDefault "DF_KEY_PASS" $ksPass

& (Join-Path $androidTools "apksigner.bat") sign --ks $keystore `
    --ks-key-alias $keyAlias --ks-pass "pass:$ksPass" --key-pass "pass:$keyPass" `
    --out $OutApk $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

Get-Item $OutApk | Select-Object FullName, Length, LastWriteTime
Get-FileHash $OutApk -Algorithm SHA256 | Format-List
exit 0

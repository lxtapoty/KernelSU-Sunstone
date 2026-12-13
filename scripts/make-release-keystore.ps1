<#
.SYNOPSIS
    生成 GitHub Actions 需要的签名密钥，并输出要填进 Secrets 的值。

.DESCRIPTION
    workflow（.github/workflows/build-sunstone-ksu.yml）读取 4 个仓库 Secret：
        KEYSTORE_BASE64 / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD

    本脚本：
      1. 用 keytool 生成（或复用）一个 JKS 密钥库；
      2. 打印 base64（单行，供 KEYSTORE_BASE64）与口令；
      3. 打印证书 SHA-256，便于和 CI 日志里的 KSU_EXPECTED_HASH 对照。

    注意：这个密钥库是长期身份。它的证书哈希会被编译进 kernelsu_custom.ko
    和 Manager APK（V2 签名校验），换密钥等于换身份，已签的模块/已装的
    Manager 会互不认。生成后务必离线备份。

.EXAMPLE
    .\scripts\make-release-keystore.ps1 -Out E:\secure\ksu-release.jks
#>
param(
    [string]$Out = "$PSScriptRoot\..\..\ksu-release.jks",
    [string]$Alias = "ksu",
    [string]$Password = "",
    [string]$Dname = "CN=Sunstone KernelSU, OU=KernelSU-Sunstone, O=DFRoot, C=CN",
    [int]$ValidityDays = 10000,
    [switch]$Force
)

$ErrorActionPreference = 'Stop'

function Find-Keytool {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME "bin\keytool.exe") }
    $candidates += "E:\GHostlock\jdk-17.0.21.1+2\bin\keytool.exe"
    $candidates += (Join-Path $PSScriptRoot "..\..\jdk-17.0.21.1+2\bin\keytool.exe")
    foreach ($c in $candidates) {
        if ($c -and (Test-Path $c)) { return $c }
    }
    $cmd = Get-Command keytool.exe -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "找不到 keytool，请设置 JAVA_HOME 或安装 JDK 17+"
}

if ([string]::IsNullOrWhiteSpace($Password)) {
    $bytes = New-Object byte[] 24
    [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $Password = [Convert]::ToBase64String($bytes).Replace('/', 'A').Replace('+', 'B').Replace('=', '')
    Write-Host "已生成随机口令（请记录）：$Password" -ForegroundColor Yellow
}

$Out = [IO.Path]::GetFullPath($Out)
if ((Test-Path $Out) -and -not $Force) {
    throw "已存在 $Out ；确要覆盖请加 -Force（旧密钥将无法再匹配已发布的 Manager/模块）"
}

# keytool 不会自己建目录；父目录不存在时会报
#   java.io.FileNotFoundException: <path> (系统找不到指定的路径。)
$outDir = Split-Path -Parent $Out
if ($outDir -and -not (Test-Path $outDir)) {
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    Write-Host "已创建目录: $outDir"
}

$keytool = Find-Keytool
Write-Host "keytool: $keytool"
Write-Host "生成密钥库: $Out (alias=$Alias, RSA 2048, ${ValidityDays}d)"

# keytool 把进度写到 stderr；在 $ErrorActionPreference='Stop' 下会被当成
# 终止错误，所以这里临时放宽，只用退出码判断成功与否。
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$genLog = & $keytool -genkeypair -v `
    -keystore $Out -storetype JKS `
    -alias $Alias -keyalg RSA -keysize 2048 -validity $ValidityDays `
    -storepass $Password -keypass $Password `
    -dname $Dname 2>&1
$genRc = $LASTEXITCODE
$ErrorActionPreference = $prevEap

if ($genRc -ne 0) {
    Write-Host ""
    Write-Host "keytool 输出：" -ForegroundColor Yellow
    $genLog | ForEach-Object { Write-Host "  $_" }
    throw @"
keytool 生成失败 (rc=$genRc)
常见原因：
  1. 目标目录不存在或没有写权限 —— 换一个存在的目录，例如 -Out `$env:USERPROFILE\ksu-release.jks
  2. 该文件已存在但口令不同 —— 加 -Force 覆盖，或换 -Out 路径
  3. 口令少于 6 位 —— keytool 要求至少 6 个字符
  4. 没装 JDK / JAVA_HOME 指向 JRE —— 用 `$keytool 手动试一次
"@
}

# KEYSTORE_BASE64 必须是单行 base64（workflow 用 base64 -d 还原）
$b64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($Out))

Write-Host ""
Write-Host "==================== 填进 GitHub Secrets ====================" -ForegroundColor Cyan
Write-Host "KEYSTORE_BASE64     = <下面这一整行，不要换行>"
Write-Host $b64
Write-Host "KEYSTORE_PASSWORD   = $Password"
Write-Host "KEY_ALIAS           = $Alias"
Write-Host "KEY_PASSWORD        = $Password"
Write-Host "=============================================================" -ForegroundColor Cyan

Write-Host ""
Write-Host "证书指纹（用于核对 CI 日志里的 KSU_EXPECTED_HASH）：" -ForegroundColor Cyan
$ErrorActionPreference = 'Continue'
& $keytool -list -v -keystore $Out -alias $Alias -storepass $Password 2>&1 |
    Select-String -Pattern 'SHA256:|Owner:|Valid from'
$ErrorActionPreference = 'Stop'

Write-Host ""
Write-Host "提示：" -ForegroundColor Yellow
Write-Host "  1. $Out 是长期身份，请离线备份，不要提交到仓库。"
Write-Host "  2. base64 建议用 Set-Clipboard 复制，避免复制到换行："
Write-Host "     [Convert]::ToBase64String([IO.File]::ReadAllBytes('$Out')) | Set-Clipboard"

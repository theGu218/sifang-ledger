# 在项目根目录运行。-SelfTest 只使用内存样本，无需 SDK、APK 或签名私钥。
[CmdletBinding()]
param(
    [string]$ApkPath = 'build/app/outputs/flutter-apk/app-release.apk',
    [string]$MergedManifestPath = '',
    [switch]$RequireReleaseCert,
    [string]$ExpectedSha256 = '',
    [string]$SdkDir = '',
    [switch]$SelfTest
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$OutputEncoding = [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

function Assert-NoNetworkPermission([string]$Text, [string]$Source) {
    if ([string]::IsNullOrWhiteSpace($Text)) { throw "$Source 没有返回权限信息。" }
    if ($Text -cmatch 'android\.permission\.(INTERNET|ACCESS_NETWORK_STATE)') {
        throw "$Source 含禁止权限 $($Matches[0])。"
    }
}

function Assert-MergedManifest([string]$Text) {
    # 按 XML 命名空间读取实际属性，注释里的 allowBackup 不算数。
    $xml = [System.Xml.XmlDocument]::new()
    $xml.XmlResolver = $null
    $xml.LoadXml($Text)
    $android = 'http://schemas.android.com/apk/res/android'
    foreach ($node in $xml.SelectNodes('/manifest/*[starts-with(name(), "uses-permission")]')) {
        Assert-NoNetworkPermission $node.GetAttribute('name', $android) '合并清单'
    }
    $app = $xml.SelectSingleNode('/manifest/application')
    if ($null -eq $app -or $app.GetAttribute('allowBackup', $android) -cne 'false') {
        throw '合并清单的 application 必须显式设置 android:allowBackup="false"。'
    }
}

function Assert-ApkAllowBackupFalse([string]$XmlTreeText) {
    # 直接从待核验 APK 内部的二进制 AndroidManifest.xml 检查 application 的 allowBackup="false"。
    if ([string]::IsNullOrWhiteSpace($XmlTreeText)) { throw '未能从成品 APK 读取 AndroidManifest.xml。' }
    $inAppAttrs = $false
    $allowBackupFalse = $false
    foreach ($line in ($XmlTreeText -split "\r?\n")) {
        if ($line -match '^\s*E:\s+(\S+)') {
            if (-not $inAppAttrs) {
                if ($Matches[1] -ceq 'application') { $inAppAttrs = $true }
            } else {
                # 已进入子元素（如 activity）或离开 application，停止扫描直接属性。
                break
            }
            continue
        }
        if ($inAppAttrs -and $line -cmatch 'A:\s+http://schemas\.android\.com/apk/res/android:allowBackup(?:\(0x[0-9a-fA-F]+\))?=(?:false|\(type 0x12\)0x0)\s*$') {
            $allowBackupFalse = $true
            break
        }
    }
    if (-not $allowBackupFalse) {
        throw '成品 APK 内部清单的 application 必须显式设置 android:allowBackup="false"。'
    }
}

function Assert-ApkSignature([int]$ExitCode, [string]$Report, [bool]$RequireRelease, [string]$Expected) {
    # 签名有效性以 apksigner verify 退出码为准。只解析签名证书，忽略公钥摘要。
    if ($ExitCode -ne 0) { throw "apksigner 验签失败，退出码 $ExitCode。" }
    $dns = [regex]::Matches($Report, '(?m)^Signer #\d+ certificate DN: [^\r\n]+')
    if ($dns.Count -eq 0) { throw '无法识别签名证书 DN。' }
    foreach ($dn in $dns) {
        if ($RequireRelease -and $dn.Value -match 'Android Debug') {
            throw '正式发布禁止使用 Android Debug 证书。'
        }
    }
    if ($Expected.Length -eq 0) { return }

    $expectedHex = $Expected -replace '[ :]', ''
    if ($expectedHex -notmatch '^[0-9a-f]{64}\z') { throw '预期 SHA-256 应为 64 位十六进制。' }
    $digests = [regex]::Matches($Report, '(?m)^Signer #\d+ certificate SHA-256 digest: ([^\r\n]+)')
    if ($digests.Count -ne 1 -or $dns.Count -ne 1) { throw '无法确定唯一的签名证书 SHA-256。' }
    $actualHex = $digests[0].Groups[1].Value -replace '[ :]', ''
    if ($actualHex -notmatch '^[0-9a-f]{64}\z' -or $actualHex -ine $expectedHex) {
        throw '签名证书 SHA-256 与预期不符。'
    }
}

function Find-BuildTools([string]$Sdk) {
    if ($Sdk) {
        $roots = @($Sdk)
    } else {
        $roots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)
        if (Test-Path -LiteralPath 'android/local.properties' -PathType Leaf) {
            foreach ($line in Get-Content -LiteralPath 'android/local.properties' -Encoding UTF8) {
                if ($line -match '^\s*sdk\.dir\s*=\s*(.+)$') {
                    # 还原 Java properties 中 Windows 盘符和路径的转义。
                    $roots += $Matches[1].Trim().Replace('\:', ':').Replace('\\', '\')
                    break
                }
            }
        }
    }
    foreach ($root in $roots) {
        if (-not $root) { continue }
        $dir = Join-Path $root 'build-tools'
        if (-not (Test-Path -LiteralPath $dir -PathType Container)) { continue }
        # 按版本号排序，避免把 35.0.9 排到 35.0.10 前面。
        $latest = Get-ChildItem -LiteralPath $dir -Directory |
            Where-Object { $_.Name -match '^\d+\.\d+\.\d+(-.+)?$' } |
            Sort-Object -Property @{ Expression = { [version]($_.Name.Split('-')[0]) } },
                @{ Expression = { $_.Name -notmatch '-' } }, Name -Descending |
            Select-Object -First 1
        if ($null -eq $latest) { continue }
        foreach ($name in 'aapt2.exe', 'apksigner.bat') {
            if (-not (Test-Path -LiteralPath (Join-Path $latest.FullName $name) -PathType Leaf)) {
                throw "最新 build-tools 目录 $($latest.FullName) 缺少 $name。"
            }
        }
        return $latest.FullName
    }
    throw '未找到 Android SDK build-tools，请用 -SdkDir 指定本机 SDK 目录。'
}

function Assert-Rejected([string]$Reason, [scriptblock]$Check) {
    try {
        & $Check
    } catch {
        if (-not $_.Exception.Message.Contains($Reason)) { throw }
        Write-Host "自检通过，已按预期拦截：$($_.Exception.Message)"
        return
    }
    throw "自检失败，应拦截却放行了 $Reason。"
}

function Invoke-SelfTest {
    $manifest = '<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:allowBackup="false"/></manifest>'
    $sha = 'ab' * 32
    $report = "Signer #1 certificate DN: CN=Release" + [Environment]::NewLine +
        "Signer #1 certificate SHA-256 digest: $sha"
    $xmlTree = "    E: manifest (line=2)" + [Environment]::NewLine +
        "      E: application (line=10)" + [Environment]::NewLine +
        "        A: http://schemas.android.com/apk/res/android:allowBackup(0x01010280)=false" + [Environment]::NewLine +
        "        E: activity (line=15)"
    $xmlTreeLegacy = $xmlTree.Replace('=false', '=(type 0x12)0x0')
    Assert-MergedManifest $manifest
    Assert-ApkAllowBackupFalse $xmlTree
    Assert-ApkAllowBackupFalse $xmlTreeLegacy
    Assert-NoNetworkPermission "package: demo" 'APK'
    Assert-ApkSignature 0 $report $true ('AB: ' * 31 + 'AB')
    $debug = $report.Replace('Release', 'Android Debug')
    Assert-ApkSignature 0 $debug $false ''
    Write-Host '自检通过，已放行干净样本和允许的测试签名。'

    foreach ($permission in 'android.permission.INTERNET', 'android.permission.ACCESS_NETWORK_STATE') {
        $entry = '<uses-permission-sdk-23 android:name="' + $permission + '"/>'
        $badManifest = $manifest.Replace('<application', $entry + '<application')
        Assert-Rejected $permission { Assert-MergedManifest $badManifest }
        Assert-Rejected $permission { Assert-NoNetworkPermission "uses-permission: name='$permission'" 'APK' }
    }
    Assert-Rejected 'allowBackup' { Assert-MergedManifest $manifest.Replace('android:allowBackup="false"', '') }
    Assert-Rejected 'allowBackup' { Assert-MergedManifest $manifest.Replace('false', 'true') }
    Assert-Rejected 'allowBackup' { Assert-ApkAllowBackupFalse $xmlTree.Replace('=false', '=true') }
    Assert-Rejected 'allowBackup' { Assert-ApkAllowBackupFalse ($xmlTree -replace '[^\r\n]*allowBackup[^\r\n]*', '') }
    Assert-Rejected 'Android Debug' { Assert-ApkSignature 0 $debug $true '' }
    Assert-Rejected '与预期不符' { Assert-ApkSignature 0 $report $false ('cd' * 32) }
    Assert-Rejected '64 位十六进制' { Assert-ApkSignature 0 $report $true ' : ' }
    $noDigest = $report.Replace('certificate SHA-256', 'public key SHA-256')
    Assert-Rejected '无法确定唯一' { Assert-ApkSignature 0 $noDigest $true $sha }
    Assert-Rejected '验签失败' { Assert-ApkSignature 1 $report $false '' }
    Assert-Rejected '无法识别' { Assert-ApkSignature 0 '' $true '' }
    Write-Host '离线自检全部通过。'
}

try {
    if ($SelfTest) {
        Invoke-SelfTest
        exit 0
    }
    if (-not (Test-Path -LiteralPath $ApkPath -PathType Leaf)) { throw "未找到 APK 文件 $ApkPath。" }
    $apk = (Get-Item -LiteralPath $ApkPath).FullName
    $tools = Find-BuildTools $SdkDir
    Write-Host "使用 Android 构建工具 $tools"

    $permissions = & (Join-Path $tools 'aapt2.exe') dump permissions $apk
    if ($LASTEXITCODE -ne 0) { throw "aapt2 读取 APK 权限失败，退出码 $LASTEXITCODE。" }
    Assert-NoNetworkPermission ($permissions -join [Environment]::NewLine) '成品 APK'
    Write-Host '成品 APK 未发现 INTERNET 和 ACCESS_NETWORK_STATE 权限。'

    $xmlTree = & (Join-Path $tools 'aapt2.exe') dump xmltree $apk --file AndroidManifest.xml
    if ($LASTEXITCODE -ne 0) { throw "aapt2 读取 APK 内部清单失败，退出码 $LASTEXITCODE。" }
    Assert-ApkAllowBackupFalse ($xmlTree -join [Environment]::NewLine)
    Write-Host '成品 APK 内部清单已显式关闭系统自动云备份（allowBackup="false"）。'

    $report = & (Join-Path $tools 'apksigner.bat') verify --verbose --print-certs $apk
    Assert-ApkSignature $LASTEXITCODE ($report -join [Environment]::NewLine) $RequireReleaseCert.IsPresent $ExpectedSha256
    Write-Host '成品 APK 验签通过。'

    # 仅在显式指定清单路径，或核验当前工作区默认 Release APK 时才补充检查本地合并清单，
    # 避免检查外部下载/历史版本 APK 时误用当前工作区的构建中间产物。
    $defaultApk = [System.IO.Path]::GetFullPath((Join-Path (Get-Location).Path 'build/app/outputs/flutter-apk/app-release.apk'))
    $dir = 'build/app/intermediates/merged_manifests/release'
    $manifests = @()
    if ($MergedManifestPath) {
        if (-not (Test-Path -LiteralPath $MergedManifestPath -PathType Leaf)) {
            throw "未找到指定的合并清单 $MergedManifestPath。"
        }
        $manifests = @(Get-Item -LiteralPath $MergedManifestPath)
    } elseif ($apk -ieq $defaultApk -and (Test-Path -LiteralPath $dir -PathType Container)) {
        $manifests = @(Get-ChildItem -LiteralPath $dir -Filter AndroidManifest.xml -File -Recurse)
    }
    foreach ($manifest in $manifests) {
        Write-Host "正在补充核对本地合并清单 $($manifest.FullName)"
        Assert-MergedManifest (Get-Content -LiteralPath $manifest.FullName -Encoding UTF8 -Raw)
    }
    Write-Host '本次离线核验通过。'
    exit 0
} catch {
    [Console]::Error.WriteLine("核验失败：$($_.Exception.Message)")
    exit 1
}

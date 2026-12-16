param(
    [string]$Serial = "192.168.0.250:5555",
    [string]$PublicUrl = "https://node.tailcbb149.ts.net:9443",
    [string]$P12 = (Join-Path $PSScriptRoot "zd1-ca\server.p12"),
    [string]$PasswordFile = (Join-Path $PSScriptRoot "zd1-ca\server-password.txt"),
    [string]$Password = "",
    [int]$Port = 9443,
    [switch]$Status
)

$ErrorActionPreference = "Stop"
$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) { throw "adb が見つかりません: $adb" }
$package = "com.hakurei.zd1dvr"

if ($Status) {
    & $adb -s $Serial shell "run-as $package cat shared_prefs/zd1dvr.xml" 2>&1
    Write-Host ""
    & $adb -s $Serial logcat -d -v time -s ZD1DVR | Select-Object -Last 12
    exit 0
}

if (-not $Password) {
    if (-not (Test-Path $PasswordFile)) { throw "PKCS12パスワードがありません: $PasswordFile" }
    $Password = (Get-Content $PasswordFile -Raw).Trim()
}
if (-not (Test-Path $P12)) { throw "PKCS12 が見つかりません: $P12" }

$tmpP12 = "/data/local/tmp/zd1-server.p12"
$tmpXml = "/data/local/tmp/zd1dvr.xml"

Write-Host "1) PKCS12 を TT01 へ転送"
& $adb -s $Serial push $P12 $tmpP12 | Out-Null

Write-Host "2) アプリを停止"
& $adb -s $Serial shell am force-stop $package | Out-Null
Start-Sleep -Seconds 2

Write-Host "3) 現在の設定を読み込み"
$raw = & $adb -s $Serial shell "run-as $package cat shared_prefs/zd1dvr.xml" 2>&1
$text = (($raw | ForEach-Object { "$_".TrimEnd("`r") }) -join "`n").Trim()
if (-not $text -or $text -notmatch "<map") {
    $text = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map></map>"
}
[xml]$doc = $text
$map = $doc.DocumentElement
if ($map.Name -ne "map") { throw "設定XMLの形式が不正です" }

function Set-StringNode([string]$Name, [string]$Value) {
    $node = @($map.string) | Where-Object { $_ -and $_.name -eq $Name } | Select-Object -First 1
    if (-not $node) {
        $node = $doc.CreateElement("string")
        $node.SetAttribute("name", $Name)
        [void]$map.AppendChild($node)
    }
    $node.InnerText = $Value
}
function Set-BoolNode([string]$Name, [bool]$Value) {
    $node = @($map.boolean) | Where-Object { $_ -and $_.name -eq $Name } | Select-Object -First 1
    if (-not $node) {
        $node = $doc.CreateElement("boolean")
        $node.SetAttribute("name", $Name)
        [void]$map.AppendChild($node)
    }
    $node.SetAttribute("value", $(if ($Value) { "true" } else { "false" }))
}
function Set-IntNode([string]$Name, [int]$Value) {
    $node = @($map.int) | Where-Object { $_ -and $_.name -eq $Name } | Select-Object -First 1
    if (-not $node) {
        $node = $doc.CreateElement("int")
        $node.SetAttribute("name", $Name)
        [void]$map.AppendChild($node)
    }
    $node.SetAttribute("value", "$Value")
}

Set-BoolNode "tls_enabled" $true
Set-IntNode  "tls_port" $Port
Set-StringNode "tls_p12_path" ""
Set-StringNode "tls_password" $Password
Set-StringNode "public_url" $PublicUrl.TrimEnd('/')
Set-BoolNode "behind_https_proxy" $false

$xmlText = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>" + "`n" + $map.OuterXml
$localXml = Join-Path $env:TEMP "zd1dvr-https.xml"
[System.IO.File]::WriteAllText($localXml, $xmlText, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "4) 証明書と設定を書き込み"
& $adb -s $Serial push $localXml $tmpXml | Out-Null
& $adb -s $Serial shell "run-as $package cp $tmpP12 files/tls/server.p12"
& $adb -s $Serial shell "run-as $package chmod 600 files/tls/server.p12"
& $adb -s $Serial shell "run-as $package cp $tmpXml shared_prefs/zd1dvr.xml"
& $adb -s $Serial shell "run-as $package chmod 660 shared_prefs/zd1dvr.xml"

Write-Host "5) アプリを起動"
& $adb -s $Serial shell am start -n "$package/.MainActivity" | Out-Null
Start-Sleep -Seconds 7

Write-Host ""
Write-Host "設定:"
& $adb -s $Serial shell "run-as $package cat shared_prefs/zd1dvr.xml"
Write-Host ""
Write-Host "ログ:"
& $adb -s $Serial logcat -d -v time -s ZD1DVR | Select-Object -Last 12
Write-Host ""
Write-Host "確認: Invoke-WebRequest -SkipCertificateCheck $($PublicUrl.TrimEnd('/'))/healthz"

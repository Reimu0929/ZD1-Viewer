param(
    [string]$Target = "",
    [string]$Ca = "",
    [int]$ProxyPort = 18080,
    [switch]$Status,
    [switch]$Reset,
    [switch]$InstallTask
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$tailscale = "C:\Program Files\Tailscale\tailscale.exe"
if (-not (Test-Path $tailscale)) {
    $cmd = Get-Command tailscale -ErrorAction SilentlyContinue
    if ($cmd) { $tailscale = $cmd.Source } else { throw "tailscale.exe が見つかりません" }
}
$proxyScript = Join-Path $root "install-zd1-proxy.ps1"
if (-not $Ca) {
    $candidate = Join-Path $root "zd1-ca\zd1-ca.pem"
    if (Test-Path $candidate) { $Ca = $candidate }
}
if ($Ca) { $Ca = (Resolve-Path $Ca).Path }

if ($Status) {
    & $proxyScript -Status -Port $ProxyPort
    Write-Host ""
    & $tailscale serve status
    exit 0
}

if ($Reset) {
    & $tailscale serve reset
    & $proxyScript -Stop
    exit 0
}

$json = & $tailscale status --json | ConvertFrom-Json
$selfDns = $json.Self.DNSName.TrimEnd('.')
$tt01 = $null
foreach ($prop in $json.Peer.PSObject.Properties) {
    $peer = $prop.Value
    if ($peer.OS -eq "android" -and $peer.DNSName) {
        $tt01 = $peer.DNSName.TrimEnd('.')
        break
    }
}
if (-not $Target) {
    if (-not $tt01) {
        throw "Tailscale上のAndroid端末（TT01）が見つかりません。-Target を指定してください"
    }
    $Target = "https://$tt01`:9443"
}

Write-Host "ZD1 proxy を起動します..."
if ($InstallTask) {
    & $proxyScript -Target $Target -Port $ProxyPort -Ca $Ca -Start -InstallTask
} else {
    & $proxyScript -Target $Target -Port $ProxyPort -Ca $Ca -Start
}

$localTarget = "http://127.0.0.1:$ProxyPort"
Write-Host "Tailscale Serve: https://$selfDns/ -> $localTarget -> $Target"
& $tailscale serve --bg --https=443 $localTarget
if ($LASTEXITCODE -ne 0) {
    throw "tailscale serve に失敗しました。Tailscale管理画面で Serve を有効化してください"
}

Write-Host ""
Write-Host "ポート指定なしのURL:"
Write-Host "  https://$selfDns/"
Write-Host ""
Write-Host "TT01管理UI → 外部アクセス設定:"
Write-Host "  外部公開URL: https://$selfDns/"
Write-Host "  HTTPSプロキシの背後: チェック"
Write-Host ""
Write-Host "注意: このURLはtailnet内だけ。Windowsヘルパーが起動している必要があります。"

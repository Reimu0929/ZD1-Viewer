param(
    [string]$TunnelName = "zd1-tt01",
    [string]$RootDomain = "",
    [switch]$SkipLogin,
    [switch]$ValidateOnly
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$dir = Join-Path $root "cloudflared"
$exe = Join-Path $dir "cloudflared.exe"
$tokenFile = Join-Path $dir "tunnel-token.txt"
New-Item -ItemType Directory -Force -Path $dir | Out-Null

if (-not (Test-Path $exe) -or (Get-Item $exe).Length -lt 10MB) {
    if (Test-Path $exe) { Remove-Item $exe -Force -ErrorAction SilentlyContinue }
    Write-Host "cloudflared.exe を取得します..."
    $url = "https://github.com/cloudflare/cloudflared/releases/download/2026.12.0/cloudflared-windows-amd64.exe"
    Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $exe -TimeoutSec 180
}

function Assert-RootDomain {
    param([string]$Value)
    $domain = $Value.Trim().ToLowerInvariant()
    if ($domain -match '^https?://' -or $domain.Contains('/') -or $domain.Contains(' ')) {
        throw "ルートドメインだけを入力してください（例: example.com）。URLやパスは入れないでください: $Value"
    }
    # Common multi-label public suffixes. The root domain has one label before
    # these (example.co.jp); otherwise root is label.tld (example.com).
    $multiLabelSuffixes = @(
        'co.jp','ne.jp','or.jp','ac.jp','ad.jp','ed.jp','go.jp','gr.jp','lg.jp',
        'com.au','net.au','org.au','edu.au','gov.au',
        'co.uk','org.uk','me.uk','ac.uk','gov.uk',
        'co.nz','net.nz','org.nz',
        'co.kr','or.kr','ne.kr',
        'com.br','net.br','org.br',
        'com.cn','net.cn','org.cn',
        'com.tw','net.tw','org.tw',
        'co.in','net.in','org.in',
        'co.za','org.za'
    )
    $labels = $domain.Split('.')
    if ($labels.Count -lt 2) {
        throw "ルートドメインを指定してください（例: example.com）: $Value"
    }
    $tld2 = ($labels[-2..-1] -join '.')
    $expected = if ($multiLabelSuffixes -contains $tld2) { 3 } else { 2 }
    if ($labels.Count -ne $expected) {
        throw "ルートドメインを指定してください（例: example.com / example.co.jp）。サブドメインは不可です: $Value"
    }
    if ($labels[0] -in @('www','dvr','zd1')) {
        throw "サブドメインではなく、Cloudflareに登録しているルートドメインを指定してください: $Value"
    }
    return $domain
}

if ($ValidateOnly) {
    if (-not $RootDomain) { throw "-ValidateOnly には -RootDomain が必要です" }
    $checked = Assert-RootDomain $RootDomain
    Write-Host "ルートドメインOK: $checked"
    exit 0
}

$cert = Join-Path $env:USERPROFILE ".cloudflared\cert.pem"
if (-not $SkipLogin -and -not (Test-Path $cert)) {
    Write-Host ""
    Write-Host "Cloudflareにログインします。ブラウザが開きます。"
    Write-Host "対象ルートドメインがCloudflareに追加されているアカウントでログインしてください。"
    & $exe tunnel login
    if ($LASTEXITCODE -ne 0) { throw "cloudflared tunnel login failed" }
}

if (-not (Test-Path $cert)) {
    throw "Cloudflareの cert.pem がありません。先に cloudflared tunnel login を実行してください。"
}

if (-not $RootDomain) {
    $RootDomain = Read-Host "Cloudflareに登録しているルートドメインを入力してください (例: example.com。サブドメイン不可)"
}
if (-not $RootDomain) { throw "ルートドメインが空です" }
$RootDomain = Assert-RootDomain $RootDomain

Write-Host ""
Write-Host "Tunnel '$TunnelName' を作成/確認します..."
& $exe tunnel create $TunnelName
# 既存の場合はエラーになるが、token/route は続行できる。

Write-Host "DNSをルーティングします: $RootDomain -> $TunnelName"
Write-Host "注意: ルートドメインを既存サイトで使っている場合、そのDNSレコードを上書きします。"
Write-Host "      専用のルートドメイン（例: zd1dvr.com）をCloudflareに追加して使うことを推奨します。"
& $exe tunnel route dns --overwrite-dns $TunnelName $RootDomain
if ($LASTEXITCODE -ne 0) {
    throw "DNSルーティングに失敗しました。Cloudflareに $RootDomain のゾーンがあるか確認してください。サブドメインは指定できません。"
}

Write-Host "Tunnelトークンを取得します..."
$token = (& $exe tunnel token $TunnelName).Trim()
if (-not $token -or $LASTEXITCODE -ne 0) {
    throw "Tunnelトークンの取得に失敗しました"
}
Set-Content -Path $tokenFile -Value $token -Encoding ASCII

Write-Host ""
Write-Host "完了:"
Write-Host "  Tunnel: $TunnelName"
Write-Host "  公開URL: https://$RootDomain"
Write-Host "  トークン: $tokenFile"
Write-Host ""
Write-Host "次の手順:"
Write-Host "1. Cloudflare Zero Trust → Access → Applications で"
Write-Host "   https://$RootDomain を保護し、本人のメールだけ許可するポリシーを作成"
Write-Host "2. TT01管理UI → 外部アクセス設定 に https://$RootDomain を入力"
Write-Host "3. 常時稼働させる:"
Write-Host "   .\tools\cloudflared-helper.ps1 -InstallTask"
Write-Host "   または今すぐ起動:"
Write-Host "   .\tools\cloudflared-helper.ps1"

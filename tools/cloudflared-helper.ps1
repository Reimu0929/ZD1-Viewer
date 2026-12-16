param(
    [string]$Origin = "http://192.168.0.250:8080",
    [string]$Token = "",
    [string]$TokenFile = "",
    [string]$AllowedMail = "",
    [switch]$Quick,
    [switch]$InstallTask,
    [switch]$Stop,
    [switch]$Status
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$dir = Join-Path $root "cloudflared"
$exe = Join-Path $dir "cloudflared.exe"
$log = Join-Path $dir "cloudflared.log"
$err = Join-Path $dir "cloudflared.err.log"
$pidFile = Join-Path $dir "cloudflared.pid"
$defaultTokenFile = Join-Path $dir "tunnel-token.txt"
if (-not $TokenFile) { $TokenFile = $defaultTokenFile }

New-Item -ItemType Directory -Force -Path $dir | Out-Null

function Get-Cloudflared {
    if ((Test-Path $exe) -and ((Get-Item $exe).Length -gt 10MB)) { return }
    if (Test-Path $exe) {
        Write-Warning "cloudflared.exe が不完全です。再取得します。"
        Remove-Item $exe -Force -ErrorAction SilentlyContinue
    }
    Write-Host "cloudflared.exe を取得します..."
    $url = "https://github.com/cloudflare/cloudflared/releases/download/2026.12.0/cloudflared-windows-amd64.exe"
    try {
        $release = Invoke-RestMethod -Uri "https://api.github.com/repos/cloudflare/cloudflared/releases/latest" `
            -Headers @{ "User-Agent" = "zd1-dvr" } -TimeoutSec 30
        $asset = $release.assets | Where-Object { $_.name -eq "cloudflared-windows-amd64.exe" } | Select-Object -First 1
        if ($asset) { $url = $asset.browser_download_url }
    } catch {
        Write-Warning "最新版の確認に失敗しました。固定URLを使います: $($_.Exception.Message)"
    }
    Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $exe -TimeoutSec 180
}

function Get-RunningPid {
    if (-not (Test-Path $pidFile)) { return 0 }
    $value = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    $id = 0
    if (-not [int]::TryParse([string]$value, [ref]$id)) { return 0 }
    $process = Get-Process -Id $id -ErrorAction SilentlyContinue
    if ($process) { return $id }
    return 0
}

function Stop-Cloudflared {
    $id = Get-RunningPid
    if ($id -gt 0) {
        Stop-Process -Id $id -Force -ErrorAction SilentlyContinue
        Write-Host "cloudflared を停止しました: PID $id"
    } else {
        Write-Host "このスクリプトが起動した cloudflared は見つかりません。"
    }
    Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
}

function Start-Cloudflared {
    param([string[]]$Arguments)

    $running = Get-RunningPid
    if ($running -gt 0) {
        throw "cloudflared は既に起動しています (PID $running)。-Stop で停止してください。"
    }
    Remove-Item $log, $err -Force -ErrorAction SilentlyContinue
    $process = Start-Process -FilePath $exe -ArgumentList $Arguments `
        -RedirectStandardOutput $log -RedirectStandardError $err `
        -WindowStyle Hidden -PassThru
    Set-Content -Path $pidFile -Value $process.Id -Encoding ASCII
    return $process
}

function Show-QuickUrl {
    param([int]$WaitSeconds = 30)
    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    while ((Get-Date) -lt $deadline) {
        $text = ""
        if (Test-Path $err) { $text += (Get-Content $err -Raw -ErrorAction SilentlyContinue) }
        if (Test-Path $log) { $text += (Get-Content $log -Raw -ErrorAction SilentlyContinue) }
        $match = [regex]::Match($text, "https://[a-z0-9-]+\.trycloudflare\.com")
        if ($match.Success) {
            return $match.Value
        }
        Start-Sleep -Milliseconds 500
    }
    return ""
}

Get-Cloudflared

if ($Status) {
    $id = Get-RunningPid
    if ($id -gt 0) {
        Write-Host "cloudflared 稼働中: PID $id"
        Write-Host "ログ: $err"
    } else {
        Write-Host "cloudflared は停止しています。"
    }
    exit 0
}

if ($Stop) {
    Stop-Cloudflared
    exit 0
}

if ($Quick) {
    Write-Host "一時Quick Tunnelを開始します（URLは再起動で変わります）。"
    if ($AllowedMail) {
        Write-Host "メールOTP制限: $AllowedMail"
    } else {
        Write-Host "警告: -AllowedMail を指定しない場合、URLを知っている人はログイン画面に到達できます。"
    }
    Write-Host "常用する場合は -Token または -TokenFile で名前付きTunnelを使ってください。"
    $quickArgs = @("tunnel", "--url", $Origin, "--no-autoupdate")
    if ($AllowedMail) {
        $quickArgs += @("--allowed-mail", $AllowedMail)
    }
    $process = Start-Cloudflared -Arguments $quickArgs
    $url = Show-QuickUrl
    if ($url) {
        Write-Host ""
        Write-Host "外部URL: $url"
        Write-Host "TT01の管理UI → 外部アクセス設定 にこのURLを入れてください。"
        Write-Host "HTTPSプロキシの背後として扱う場合はチェックを入れてください。"
        Write-Host ""
        Write-Host "停止: .\tools\cloudflared-helper.ps1 -Stop"
    } else {
        Write-Warning "URLを取得できませんでした。ログを確認してください: $err"
        if (Get-Process -Id $process.Id -ErrorAction SilentlyContinue) {
            Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
        }
        exit 1
    }
    exit 0
}

if (-not $Token -and -not (Test-Path $TokenFile)) {
    Write-Host @"
名前付きCloudflare Tunnelを開始するには、Tunnelトークンが必要です。

初回セットアップ:
  .\tools\setup-cloudflare-tunnel.ps1

またはCloudflare Zero TrustダッシュボードでTunnelを作成し、トークンを
  tools\cloudflared\tunnel-token.txt
に保存してから、このスクリプトを実行してください。

一時的なQuick Tunnel:
  .\tools\cloudflared-helper.ps1 -Quick
"@
    exit 2
}

if ($Token) {
    Set-Content -Path $TokenFile -Value $Token -Encoding ASCII
}

if ($InstallTask) {
    $arguments = "tunnel run --token-file `"$TokenFile`" --no-autoupdate"
    $action = New-ScheduledTaskAction -Execute $exe -Argument $arguments -WorkingDirectory $dir
    $trigger = New-ScheduledTaskTrigger -AtLogOn
    $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -RestartCount 5 -RestartInterval (New-TimeSpan -Minutes 1)
    Register-ScheduledTask -TaskName "ZD1 Cloudflare Tunnel" -Action $action -Trigger $trigger `
        -Settings $settings -Description "ZD1 DVR Cloudflare Tunnel" -Force | Out-Null
    Write-Host "ログオン時の自動起動タスクを登録しました: ZD1 Cloudflare Tunnel"
    Write-Host "トークンファイル: $TokenFile"
    exit 0
}

$process = Start-Cloudflared -Arguments @("tunnel", "run", "--token-file", $TokenFile, "--no-autoupdate")
Start-Sleep -Seconds 8
Write-Host "cloudflared を開始しました: PID $($process.Id)"
Write-Host "ログ: $err"
if ($process.HasExited) {
    Write-Warning "cloudflared が終了しました。ログを確認してください。"
    Get-Content $err -ErrorAction SilentlyContinue | Select-Object -Last 40
    exit 1
}
Get-Content $err -ErrorAction SilentlyContinue | Select-Object -Last 20

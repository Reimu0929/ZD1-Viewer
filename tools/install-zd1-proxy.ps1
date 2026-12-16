param(
    [string]$Target = "https://node.tailcbb149.ts.net:9443",
    [string]$Ca = "",
    [int]$Port = 18080,
    [switch]$Start,
    [switch]$Stop,
    [switch]$Status,
    [switch]$InstallTask,
    [switch]$RemoveStartup
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
if ($Ca) { $Ca = (Resolve-Path $Ca).Path }
$exe = Join-Path $root "zd1-proxy.exe"
$pidFile = Join-Path $root "zd1-proxy.pid"
$log = Join-Path $root "zd1-proxy.log"
$err = Join-Path $root "zd1-proxy.err.log"

function Get-ProxyPid {
    if (-not (Test-Path $pidFile)) { return 0 }
    $value = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    $id = 0
    if (-not [int]::TryParse([string]$value, [ref]$id)) { return 0 }
    if (Get-Process -Id $id -ErrorAction SilentlyContinue) { return $id }
    return 0
}

function Stop-Proxy {
    $id = Get-ProxyPid
    if ($id -gt 0) {
        Stop-Process -Id $id -Force -ErrorAction SilentlyContinue
        Write-Host "ZD1 proxy を停止しました: PID $id"
    }
    Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
}

function Build-Proxy {
    $source = Join-Path $root "zd1-proxy\main.go"
    if ((Test-Path $exe) -and (Test-Path $source) -and ((Get-Item $exe).LastWriteTime -ge (Get-Item $source).LastWriteTime)) { return }
    $go = Join-Path (Split-Path -Parent $root) "third_party\go\bin\go.exe"
    if (-not (Test-Path $go)) {
        throw "zd1-proxy.exe がありません。先に tools\zd1-proxy\main.go をビルドしてください"
    }
    Push-Location (Join-Path $root "zd1-proxy")
    try {
        $env:PATH = "$(Split-Path -Parent $go);$env:PATH"
        & $go build -o $exe main.go
        if ($LASTEXITCODE -ne 0) { throw "zd1-proxy build failed" }
    } finally {
        Pop-Location
    }
}

$runKey = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
if ($RemoveStartup) {
    Remove-ItemProperty -Path $runKey -Name "ZD1 Tailscale Proxy" -ErrorAction SilentlyContinue
    Unregister-ScheduledTask -TaskName "ZD1 Tailscale Proxy" -Confirm:$false -ErrorAction SilentlyContinue
    Write-Host "自動起動設定を削除しました。"
    exit 0
}

if ($Status) {
    $id = Get-ProxyPid
    if ($id -gt 0) {
        Write-Host "ZD1 proxy 稼働中: PID $id / http://127.0.0.1:$Port -> $Target"
    } else {
        Write-Host "ZD1 proxy は停止しています。"
    }
    exit 0
}

if ($Stop) {
    Stop-Proxy
    exit 0
}

if (-not $Start -and -not $InstallTask) {
    $Start = $true
}

Build-Proxy
Stop-Proxy
Remove-Item $log, $err -Force -ErrorAction SilentlyContinue
$launchArgs = @("-listen", "127.0.0.1:$Port", "-target", $Target)
if ($Ca) { $launchArgs += @("-ca", $Ca) }
$process = Start-Process -FilePath $exe `
    -ArgumentList $launchArgs `
    -RedirectStandardOutput $log -RedirectStandardError $err `
    -WindowStyle Hidden -PassThru
Set-Content -Path $pidFile -Value $process.Id -Encoding ASCII
Write-Host "ZD1 proxy を開始しました: PID $($process.Id) / http://127.0.0.1:$Port -> $Target"

if ($InstallTask) {
    $arguments = "-listen 127.0.0.1:$Port -target `"$Target`""
    if ($Ca) { $arguments += " -ca `"$Ca`"" }
    $registered = $false
    try {
        $action = New-ScheduledTaskAction -Execute $exe -Argument $arguments -WorkingDirectory $root
        $trigger = New-ScheduledTaskTrigger -AtLogOn
        $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
            -RestartCount 5 -RestartInterval (New-TimeSpan -Minutes 1)
        Register-ScheduledTask -TaskName "ZD1 Tailscale Proxy" -Action $action -Trigger $trigger `
            -Settings $settings -Description "ZD1 DVR reverse proxy for Tailscale Serve" -Force | Out-Null
        $registered = $true
        Write-Host "ログオン時の自動起動タスクを登録しました: ZD1 Tailscale Proxy"
    } catch {
        Write-Warning "タスク登録に管理者権限が必要でした。HKCUのRunキーに登録します。"
    }
    if (-not $registered) {
        $command = "`"$exe`" $arguments"
        New-Item -Path $runKey -Force | Out-Null
        Set-ItemProperty -Path $runKey -Name "ZD1 Tailscale Proxy" -Value $command
        Write-Host "ログオン時の自動起動をHKCU Runに登録しました: ZD1 Tailscale Proxy"
    }
}

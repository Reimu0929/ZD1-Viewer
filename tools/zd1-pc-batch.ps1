param(
    [string]$BaseUrl = "https://s9408602.tailcbb149.ts.net",
    [string]$Password = "",
    [string]$Serial = "auto",
    [string]$Ffmpeg = "",
    [string]$WorkDir = "",
    [ValidateSet("auto", "qsv", "nvenc", "amf", "libx264")]
    [string]$Encoder = "auto",
    [ValidateRange(8, 64)]
    [int]$BlockMiB = 32,
    [switch]$Watch,
    [int]$Max = 0,
    [switch]$KeepTemp,
    [switch]$NoUpload,
    [string]$OutputDir = "",
    [switch]$Insecure
)

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot "zd1-pc-common.ps1")
try { [System.Net.WebRequest]::DefaultWebProxy = $null } catch { }
try {
    Add-Type -Namespace Zd1Batch -Name Power -MemberDefinition @'
[System.Runtime.InteropServices.DllImport("kernel32.dll")]
public static extern uint SetThreadExecutionState(uint esFlags);
'@ -ErrorAction Stop
    [void][Zd1Batch.Power]::SetThreadExecutionState([uint32]2147483651)
} catch { }

$script:Session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$script:Csrf = ""
$script:InsecureArgs = @{}
if ($Insecure) {
    if ($PSVersionTable.PSVersion.Major -ge 6) {
        $script:InsecureArgs["SkipCertificateCheck"] = $true
    } else {
        [System.Net.ServicePointManager]::ServerCertificateValidationCallback = { $true }
        [System.Net.ServicePointManager]::SecurityProtocol = [System.Net.SecurityProtocolType]::Tls12
    }
}

function Invoke-Zd1([string]$method, [string]$path, [object]$body) {
    $request = @{
        Uri = "$BaseUrl$path"
        Method = $method
        WebSession = $script:Session
        TimeoutSec = 30
    }
    if ($script:Csrf) { $request["Headers"] = @{ "X-CSRF-Token" = $script:Csrf } }
    if ($null -ne $body) {
        $request["ContentType"] = "application/json; charset=utf-8"
        $request["Body"] = [System.Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Compress))
    }
    $insecureArgs = $script:InsecureArgs
    return Invoke-RestMethod @insecureArgs @request
}

function Format-Duration([double]$seconds) {
    if ($seconds -lt 0 -or [double]::IsNaN($seconds)) { $seconds = 0 }
    $total = [int64][math]::Round($seconds)
    return ("{0}:{1:00}" -f [int][math]::Floor($total / 60), ($total % 60))
}

function Format-Bar([double]$percent, [int]$width = 24) {
    $p = [math]::Max(0, [math]::Min(100, $percent))
    $filled = [int][math]::Floor($p * $width / 100)
    return ("#" * $filled) + ("-" * ($width - $filled))
}

function Set-PcMode([bool]$active) {
    Invoke-Zd1 "POST" "/api/v1/pc-mode" @{ active = $active; client = "windows-batch" } | Out-Null
}

$script:PcLast = 0
function Touch-PcMode() {
    $now = [Environment]::TickCount
    if (($now - $script:PcLast) -lt 30000) { return }
    $script:PcLast = $now
    try { Set-PcMode $true } catch { }
}

function Get-Candidates() {
    $all = Invoke-Zd1 "GET" "/api/v1/recordings" $null
    $list = @($all.recordings | Where-Object {
        $_.sizeBytes -gt 0 -and
        ($_.canRetry -or $_.status -in @("pending", "failed", "partial", "transcoding"))
    })
    return @{ all = $all; candidates = $list }
}

function Show-BatchHeader([object]$data, [hashtable]$processed, [long]$done, [long]$failed) {
    $queue = @($data.candidates | Where-Object { -not $processed.ContainsKey($_.id) })
    $recordingCount = @($data.all.recordings | Where-Object { $_.status -eq "recording" }).Count
    $total = $done + $failed + $queue.Count
    $pct = if ($total -gt 0) { [math]::Round(($done + $failed) * 100.0 / $total) } else { 0 }
    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host " ZD1 Windows 連続変換" -ForegroundColor Cyan
    Write-Host (" 対象 {0}件 / 完了 {1}件 / 失敗 {2}件 / 残り {3}件" -f $total, $done, $failed, $queue.Count)
    Write-Host (" TT01録画中: {0}件 / Windows処理: ON" -f $recordingCount)
    if ($NoUpload) {
        Write-Host (" 保存先: PCのみ（アップロードなし） / {0}" -f $OutputDir) -ForegroundColor Yellow
    }
    Write-Host (" 全体 [{0}] {1,3}%" -f (Format-Bar $pct 30), $pct) -ForegroundColor Green
    Write-Host "============================================================" -ForegroundColor Cyan
    return $queue
}

try {
    Write-Host "ZD1 Windows 連続変換" -ForegroundColor Green
    Write-Host "------------------------------------"
    if ($NoUpload -and -not $OutputDir) {
        $OutputDir = Join-Path ([Environment]::GetFolderPath('MyVideos')) 'ZD1'
        if (-not $OutputDir -or $OutputDir -eq 'ZD1') {
            $OutputDir = Join-Path $env:USERPROFILE 'Videos\ZD1'
        }
    }
    $Password = Resolve-Zd1Password $Password
    if (-not $Password) { throw "パスワードが入力されていません" }
    $login = Invoke-Zd1 "POST" "/api/v1/auth/login" @{ password = $Password }
    $script:Csrf = $login.csrfToken
    if (-not $script:Csrf) { throw "ログインに失敗しました" }
    Save-Zd1Password $Password
    Write-Host "接続: $BaseUrl" -ForegroundColor DarkGray

    $adbPath = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
    $Serial = Resolve-Zd1AdbSerial $Serial $adbPath
    Write-Host "ADB: $Serial" -ForegroundColor DarkGray

    # Pause device transcoding first, then wait for any job already running.
    Set-PcMode $true
    $script:PcLast = [Environment]::TickCount
    while ($true) {
        $status = Invoke-Zd1 "GET" "/api/v1/status" $null
        if (-not $status.transcode.active) { break }
        Write-Host ("TT01側の実行中変換の完了を待っています: {0}% {1}" -f $status.transcode.progress, $status.transcode.title)
        Touch-PcMode
        Start-Sleep -Seconds 5
    }

    $processed = @{}
    $done = 0L
    $failed = 0L
    $main = Join-Path $PSScriptRoot "zd1-pc-transcode.ps1"

    while ($true) {
        if ($Max -gt 0 -and ($done + $failed) -ge $Max) { break }
        $data = Get-Candidates
        $queue = Show-BatchHeader $data $processed $done $failed
        if ($queue.Count -eq 0) {
            if (-not $Watch) { break }
            Write-Host "新しい変換候補を待っています（Ctrl+Cで終了）..." -ForegroundColor DarkGray
            Touch-PcMode
            Start-Sleep -Seconds 30
            continue
        }

        $next = $queue[0]
        Write-Host ""
        Write-Host ("現在: {0}" -f $next.title) -ForegroundColor Yellow
        Write-Host ("ID: {0} / {1} / {2}" -f $next.id, (Format-Duration ($next.durationMs / 1000.0)),
            ([math]::Round($next.sizeBytes / 1MB, 1).ToString() + " MB"))
        Write-Host "------------------------------------"

        $childArgs = @("-NoLogo", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $main,
            "-Id", $next.id, "-Password", $Password, "-NoTui", "-PcManaged",
            "-BaseUrl", $BaseUrl, "-Serial", $Serial, "-Encoder", $Encoder, "-BlockMiB", $BlockMiB)
        if ($Ffmpeg) { $childArgs += @("-Ffmpeg", $Ffmpeg) }
        if ($WorkDir) { $childArgs += @("-WorkDir", $WorkDir) }
        if ($OutputDir) { $childArgs += @("-OutputDir", $OutputDir) }
        if ($KeepTemp) { $childArgs += "-KeepTemp" }
        if ($NoUpload) { $childArgs += "-NoUpload" }
        if ($Insecure) { $childArgs += "-Insecure" }
        & powershell.exe @childArgs
        $code = $LASTEXITCODE
        $processed[$next.id] = $true
        if ($code -eq 0) { $done++ } else { $failed++ }
        $resultText = if ($code -eq 0) { if ($NoUpload) { "PCに保存" } else { "完了" } } else { "失敗 (exit=$code)" }
        Write-Host ("結果: {0}" -f $resultText) `
            -ForegroundColor $(if ($code -eq 0) { "Green" } else { "Red" })
        Touch-PcMode
    }
} catch {
    Write-Host ""
    Write-Host ("連続変換エラー: " + $_.Exception.Message) -ForegroundColor Red
} finally {
    try { Set-PcMode $false } catch { }
    try { [void][Zd1Batch.Power]::SetThreadExecutionState([uint32]2147483648) } catch { }
    Write-Host ""
    Write-Host "連続変換を終了しました。" -ForegroundColor DarkGray
}

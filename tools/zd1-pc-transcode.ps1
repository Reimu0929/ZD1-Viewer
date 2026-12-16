param(
    [string]$Id = "",
    [string]$Serial = "auto",
    [string]$BaseUrl = "https://s9408602.tailcbb149.ts.net",
    [string]$Password = "",
    [string]$Ffmpeg = "",
    [string]$WorkDir = "",
    [ValidateSet("auto", "qsv", "nvenc", "amf", "libx264")]
    [string]$Encoder = "auto",
    [ValidateRange(8, 64)]
    [int]$BlockMiB = 32,
    [switch]$KeepTemp,
    [switch]$NoUpload,
    [string]$OutputDir = "",
    [switch]$Insecure,
    [switch]$NoTui,
    [switch]$ListOnly,
    [switch]$Continuous,
    [switch]$PcManaged
)

. (Join-Path $PSScriptRoot "zd1-pc-common.ps1")

if ($Continuous) {
    $batch = Join-Path $PSScriptRoot 'zd1-pc-batch.ps1'
    if (-not (Test-Path $batch)) { throw "連続処理スクリプトが見つかりません: $batch" }
    $batchArgs = @{
        Password = $Password
        BaseUrl = $BaseUrl
        Serial = $Serial
        Ffmpeg = $Ffmpeg
        WorkDir = $WorkDir
        Encoder = $Encoder
        BlockMiB = $BlockMiB
        Watch = $true
        OutputDir = $OutputDir
    }
    if ($Insecure) { $batchArgs["Insecure"] = $true }
    if ($KeepTemp) { $batchArgs["KeepTemp"] = $true }
    if ($NoUpload) { $batchArgs["NoUpload"] = $true }
    & $batch @batchArgs
    exit $LASTEXITCODE
}

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
$root = Split-Path -Parent $PSScriptRoot
$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"

# ------------------------------------------------------------------ helpers
function Get-ArgLine([object[]]$items) {
    $quoted = foreach ($item in $items) {
        $value = [string]$item
        if ($value -match '\s' -and -not $value.StartsWith('"')) {
            '"' + $value + '"'
        } else {
            $value
        }
    }
    return ($quoted -join " ")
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

function Get-CharWidth([int]$code) {
    if ($code -eq 0 -or ($code -ge 0x0300 -and $code -le 0x036F)) { return 0 }
    if (($code -ge 0x1100 -and $code -le 0x115F) -or
        ($code -ge 0x2E80 -and $code -le 0xA4CF) -or
        ($code -ge 0xAC00 -and $code -le 0xD7A3) -or
        ($code -ge 0xF900 -and $code -le 0xFAFF) -or
        ($code -ge 0xFE10 -and $code -le 0xFE6F) -or
        ($code -ge 0xFF00 -and $code -le 0xFF60) -or
        ($code -ge 0xFFE0 -and $code -le 0xFFE6) -or
        ($code -ge 0x1F300 -and $code -le 0x1FAFF)) { return 2 }
    return 1
}

function Get-DisplayWidth([string]$text) {
    $width = 0
    foreach ($ch in ([string]$text).ToCharArray()) {
        $width += Get-CharWidth ([int][char]$ch)
    }
    return $width
}

function Fit-Text([string]$text, [int]$width) {
    if ($width -lt 1) { return "" }
    $value = ([string]$text) -replace "[`r`n]", " "
    $used = 0
    $builder = New-Object System.Text.StringBuilder
    foreach ($ch in $value.ToCharArray()) {
        $cw = Get-CharWidth ([int][char]$ch)
        if ($used + $cw -gt $width) { break }
        [void]$builder.Append($ch)
        $used += $cw
    }
    if ($used -lt $width) { [void]$builder.Append(" " * ($width - $used)) }
    return $builder.ToString()
}

function Get-ConsoleWidth {
    try {
        return [math]::Max(60, [Console]::WindowWidth - 1)
    } catch {
        return 100
    }
}

# ------------------------------------------------------------------ UI
$script:UseTui = (-not $NoTui) -and (-not [Console]::IsInputRedirected) -and (-not [Console]::IsOutputRedirected)
$script:Ui = $null
$script:UiDrawn = 0
$script:UiLastRender = 0
$script:PlainLastRender = 0

function Initialize-Ui([string]$title, [string]$target) {
    $script:Ui = @{
        Title = $title
        Target = $target
        Started = Get-Date
        Message = "準備中"
        Phases = @(
            @{ Label = "TS取得"; Weight = 55; Pct = 0; State = "waiting"; Detail = "待機" },
            @{ Label = "エンコード"; Weight = 33; Pct = 0; State = "waiting"; Detail = "待機" },
            @{ Label = "アップロード"; Weight = 10; Pct = 0; State = "waiting"; Detail = "待機" },
            @{ Label = "完了処理"; Weight = 2; Pct = 0; State = "waiting"; Detail = "待機" }
        )
    }
    $script:UiDrawn = 0
    if ($script:UseTui) {
        try { [Console]::CursorVisible = $false } catch { }
        Clear-Host
    }
    Render-Ui -Force
}

function Get-OverallPercent {
    if ($null -eq $script:Ui) { return 0 }
    $total = 0.0
    $weight = 0.0
    foreach ($phase in $script:Ui.Phases) {
        $total += [double]$phase.Weight * ([double]$phase.Pct / 100.0)
        $weight += [double]$phase.Weight
    }
    if ($weight -le 0) { return 0 }
    return [math]::Max(0, [math]::Min(100, [math]::Round($total * 100.0 / $weight)))
}

function Render-Ui([switch]$Force) {
    if ($null -eq $script:Ui) { return }
    $now = [Environment]::TickCount

    if (-not $script:UseTui) {
        if (-not $Force -and ($now - $script:PlainLastRender) -lt 5000) { return }
        $script:PlainLastRender = $now
        $active = $null
        foreach ($phase in $script:Ui.Phases) {
            if ($phase.State -eq "running" -or $phase.State -eq "retry" -or $phase.State -eq "error") { $active = $phase; break }
        }
        if ($null -ne $active) {
            Write-Host ("[{0}] {1,3}% {2}" -f $active.Label, [int]$active.Pct, $active.Detail)
        } else {
            Write-Host $script:Ui.Message
        }
        return
    }

    if (-not $Force -and ($now - $script:UiLastRender) -lt 450) { return }
    $script:UiLastRender = $now

    $w = Get-ConsoleWidth
    $inner = $w - 4
    $border = "+" + ("-" * ($w - 2)) + "+"
    $lines = New-Object System.Collections.Generic.List[string]
    $colors = New-Object System.Collections.Generic.List[string]
    $lines.Add($border); $colors.Add("DarkGray")
    $lines.Add("| " + (Fit-Text ("ZD1 PC変換  Windows / adb + ffmpeg") $inner) + " |"); $colors.Add("White")
    $lines.Add("| " + (Fit-Text ("接続: " + $BaseUrl) $inner) + " |"); $colors.Add("Gray")
    $lines.Add("| " + (Fit-Text ("対象: " + $script:Ui.Target) $inner) + " |"); $colors.Add("Gray")
    $lines.Add($border); $colors.Add("DarkGray")

    for ($i = 0; $i -lt $script:Ui.Phases.Count; $i++) {
        $phase = $script:Ui.Phases[$i]
        $mark = "  "
        $color = "Gray"
        if ($phase.State -eq "done") { $mark = "OK"; $color = "Green" }
        elseif ($phase.State -eq "running") { $mark = ">>"; $color = "Yellow" }
        elseif ($phase.State -eq "retry") { $mark = "!!"; $color = "DarkYellow" }
        elseif ($phase.State -eq "error") { $mark = "XX"; $color = "Red" }
        $bar = Format-Bar $phase.Pct 20
        $detail = Fit-Text ([string]$phase.Detail) ([math]::Max(1, $inner - 43))
        $text = "[{0}] {1}. {2,-12} [{3}] {4,3}%  {5}" -f $mark, ($i + 1), $phase.Label, $bar, [int]$phase.Pct, $detail
        $line = "| " + (Fit-Text $text $inner) + " |"
        $lines.Add($line); $colors.Add($color)
    }

    $overall = Get-OverallPercent
    $elapsed = ((Get-Date) - $script:Ui.Started).TotalSeconds
    $lines.Add($border); $colors.Add("DarkGray")
    $lines.Add("| " + (Fit-Text ("全体 [{0}] {1,3}%   経過 {2}" -f (Format-Bar $overall 28), $overall, (Format-Duration $elapsed)) $inner) + " |"); $colors.Add("Cyan")
    $lines.Add("| " + (Fit-Text ([string]$script:Ui.Message) $inner) + " |"); $colors.Add("White")
    $lines.Add($border); $colors.Add("DarkGray")

    try {
        [Console]::SetCursorPosition(0, 0)
        for ($i = 0; $i -lt $lines.Count; $i++) {
            $line = Fit-Text $lines[$i] $w
            Write-Host $line -ForegroundColor $colors[$i]
        }
        if ($script:UiDrawn -gt $lines.Count) {
            for ($i = $lines.Count; $i -lt $script:UiDrawn; $i++) {
                Write-Host (" " * $w)
            }
        }
        $script:UiDrawn = $lines.Count
    } catch {
        $script:UseTui = $false
    }
}

function Update-Phase([int]$index, [string]$state, [double]$percent, [string]$detail, [switch]$Force) {
    if ($null -eq $script:Ui) { return }
    if ($script:PcModeReady) { Touch-PcMode }
    if ($index -lt 0 -or $index -ge $script:Ui.Phases.Count) { return }
    $phase = $script:Ui.Phases[$index]
    $changed = ($phase.State -ne $state)
    $phase.State = $state
    $phase.Pct = [math]::Max(0, [math]::Min(100, $percent))
    if ($null -ne $detail) { $phase.Detail = $detail }
    if ($state -eq "running" -or $state -eq "retry" -or $state -eq "done" -or $state -eq "error") {
        $script:Ui.Message = ("{0}: {1}" -f $phase.Label, $phase.Detail)
    }
    Render-Ui -Force:($Force -or $changed)
}

function Complete-Phase([int]$index, [string]$detail) {
    Update-Phase $index "done" 100 $detail -Force
}

function Write-Status([string]$text, [string]$color = "Yellow") {
    if ($null -ne $script:Ui) {
        $script:Ui.Message = $text
        Render-Ui -Force
    } else {
        Write-Host $text -ForegroundColor $color
    }
}

function Close-Ui {
    if ($script:UseTui) {
        try { [Console]::CursorVisible = $true } catch { }
        try { [Console]::SetCursorPosition(0, [math]::Max(0, $script:UiDrawn + 1)) } catch { }
    }
}

# ------------------------------------------------------------------ keep awake / proxy
# A corporate/school HTTP proxy must not be used for the local helper/Tailscale.
try { [System.Net.WebRequest]::DefaultWebProxy = $null } catch { }

try {
    Add-Type -Namespace Zd1 -Name Power -MemberDefinition @'
[System.Runtime.InteropServices.DllImport("kernel32.dll")]
public static extern uint SetThreadExecutionState(uint esFlags);
'@ -ErrorAction Stop
    [void][Zd1.Power]::SetThreadExecutionState([uint32]2147483651)
} catch {
    Write-Host "スリープ防止を設定できません: $($_.Exception.Message)" -ForegroundColor DarkYellow
}

# ------------------------------------------------------------------ HTTP
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$csrf = ""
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
        WebSession = $session
        TimeoutSec = 30
    }
    if ($csrf) { $request["Headers"] = @{ "X-CSRF-Token" = $csrf } }
    if ($null -ne $body) {
        $json = $body | ConvertTo-Json -Compress
        $request["ContentType"] = "application/json; charset=utf-8"
        $request["Body"] = [System.Text.Encoding]::UTF8.GetBytes($json)
    }
    $insecureArgs = $script:InsecureArgs
    return Invoke-RestMethod @insecureArgs @request
}

$script:PcModeReady = $false
$script:PcModeLast = 0

function Set-PcMode([bool]$active) {
    try {
        Invoke-Zd1 "POST" "/api/v1/pc-mode" @{
            active = $active
            client = "windows"
        } | Out-Null
    } catch {
        if ($null -ne $script:Ui) {
            Write-Status ("PC処理モードを" + $(if ($active) { "開始" } else { "終了" }) + "できません: " + $_.Exception.Message)
        }
    }
}

function Touch-PcMode() {
    if (-not $script:PcModeReady) { return }
    $now = [Environment]::TickCount
    if (($now - $script:PcModeLast) -lt 30000) { return }
    $script:PcModeLast = $now
    Set-PcMode $true
}

function Get-ProgressSeconds([string]$path) {
    if (-not (Test-Path $path)) { return 0.0 }
    $seconds = 0.0
    foreach ($line in (Get-Content $path -Tail 40 -ErrorAction SilentlyContinue)) {
        if ($line -match '^out_time_us=(\d+)') {
            $seconds = [double]$matches[1] / 1000000.0
        } elseif ($line -match '^out_time_ms=(\d+)') {
            $seconds = [double]$matches[1] / 1000000.0
        }
    }
    return $seconds
}

function Set-External([string]$action, [string]$phase, [int]$progress, [string]$message,
                      [string]$encoderName = "", [switch]$Strict) {
    if (-not $Id) { return }
    try {
        Invoke-Zd1 "POST" "/api/v1/recordings/$([uri]::EscapeDataString($Id))/external" @{
            id = $Id
            action = $action
            phase = $phase
            progress = $progress
            message = $message
            encoder = $encoderName
        } | Out-Null
    } catch {
        $detail = $_.Exception.Message
        if ($_.ErrorDetails.Message) { $detail += " " + $_.ErrorDetails.Message }
        if ($Strict) { throw ("変換を開始できません: " + $detail) }
        if ($null -ne $script:Ui) { Write-Status ("TT01へ変換状態を送信できません: " + $detail) }
        else { Write-Warning $detail }
    }
}

# ------------------------------------------------------------------ MP4 validation
function Test-Mp4([string]$path, [double]$expectedSec = 0) {
    if (-not $path -or -not (Test-Path $path)) { return $null }
    $file = Get-Item $path
    if ($file.Length -lt 1MB) { return $null }
    $probe = Join-Path (Split-Path $Ffmpeg) "ffprobe.exe"
    if (-not (Test-Path $probe)) {
        return @{ DurationSec = 0; Size = $file.Length; Valid = $true }
    }
    $raw = & $probe -v error -show_entries format=duration -show_entries stream=codec_type,width,height -of json $path 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $raw) { return $null }
    try {
        $info = (($raw -join "`n") | ConvertFrom-Json)
    } catch {
        return $null
    }
    $hasVideo = $false
    foreach ($stream in @($info.streams)) {
        if ($stream.codec_type -eq "video") { $hasVideo = $true }
    }
    if (-not $hasVideo) { return $null }
    $duration = 0.0
    if ($info.format -and $info.format.duration) { [void][double]::TryParse($info.format.duration, [ref]$duration) }
    if ($duration -le 0) { return $null }
    if ($expectedSec -gt 0 -and $duration -lt [math]::Max(20.0, $expectedSec * 0.90)) {
        return $null
    }
    return @{ DurationSec = $duration; Size = $file.Length; Valid = $true }
}

function Get-RemoteSize([string]$remote) {
    $text = (& $adb -s $Serial shell "stat -c %s $remote 2>/dev/null" 2>$null) -join ""
    $value = 0L
    [void][int64]::TryParse($text.Trim(), [ref]$value)
    return $value
}

# ------------------------------------------------------------------ recording menu
function Get-StatusLabel([string]$status) {
    switch ($status) {
        "scheduled" { "予約" }
        "recording" { "録画中" }
        "pending" { "変換待ち" }
        "transcoding" { "変換中" }
        "completed" { "完了" }
        "partial" { "一部" }
        "failed" { "失敗" }
        "missed" { "未実行" }
        "canceled" { "取消" }
        default { $status }
    }
}

function Select-Recording([object[]]$items) {
    if ($items.Count -eq 0) { return $null }
    if (-not $script:UseTui -or [Console]::IsInputRedirected) {
        for ($i = 0; $i -lt $items.Count; $i++) {
            $r = $items[$i]
            Write-Host ("[{0}] [{1}] {2}  {3}  {4}" -f ($i + 1), (Get-StatusLabel $r.status),
                $r.title, (Format-Duration ($r.durationMs / 1000.0)), ([math]::Round($r.sizeBytes / 1MB, 1).ToString() + " MB"))
        }
        $answer = Read-Host "番号を選択 (1-$($items.Count), Enterで中止)"
        $index = 0
        if (-not [int]::TryParse($answer, [ref]$index) -or $index -lt 1 -or $index -gt $items.Count) { return $null }
        return $items[$index - 1]
    }

    $selected = 0
    $offset = 0
    $maxRows = 12
    try { [Console]::CursorVisible = $false } catch { }
    while ($true) {
        if ($selected -lt $offset) { $offset = $selected }
        if ($selected -ge $offset + $maxRows) { $offset = $selected - $maxRows + 1 }
        Clear-Host
        Write-Host "ZD1 PC変換 — 変換する録画を選択" -ForegroundColor Cyan
        Write-Host "↑↓: 選択   Enter: 開始   Q: 終了"
        Write-Host ""
        $last = [math]::Min($items.Count - 1, $offset + $maxRows - 1)
        for ($i = $offset; $i -le $last; $i++) {
            $r = $items[$i]
            $line = "{0} [{1}] {2}  {3}  {4}  {5}" -f $(if ($i -eq $selected) { ">" } else { " " }),
                (Get-StatusLabel $r.status), $r.id,
                (Format-Duration ($r.durationMs / 1000.0)),
                ([math]::Round($r.sizeBytes / 1MB, 1).ToString() + " MB"), $r.title
            $line = Fit-Text $line (Get-ConsoleWidth)
            if ($i -eq $selected) {
                Write-Host $line -ForegroundColor Black -BackgroundColor Cyan
            } else {
                Write-Host $line
            }
        }
        $key = [Console]::ReadKey($true)
        switch ($key.Key) {
            "UpArrow" { if ($selected -gt 0) { $selected-- } }
            "DownArrow" { if ($selected -lt $items.Count - 1) { $selected++ } }
            "Home" { $selected = 0 }
            "End" { $selected = $items.Count - 1 }
            "Enter" { try { [Console]::CursorVisible = $true } catch { }; return $items[$selected] }
            "Escape" { try { [Console]::CursorVisible = $true } catch { }; return $null }
            default {
                if ($key.KeyChar -eq "q" -or $key.KeyChar -eq "Q") {
                    try { [Console]::CursorVisible = $true } catch { }
                    return $null
                }
            }
        }
    }
}

# ------------------------------------------------------------------ main
Write-Host "ZD1 PC変換 (Windows / adb + ffmpeg)" -ForegroundColor Green
Write-Host "------------------------------------"

if (-not (Test-Path $adb)) { throw "adb が見つかりません: $adb" }
if (-not $Ffmpeg) {
    $candidate = Get-ChildItem (Join-Path $root "third_party\ffmpeg") -Recurse -Filter ffmpeg.exe -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($candidate) { $Ffmpeg = $candidate.FullName }
}
if (-not $Ffmpeg -or -not (Test-Path $Ffmpeg)) {
    throw "ffmpeg.exe が見つかりません。-Ffmpeg でパスを指定してください。"
}
$Serial = Resolve-Zd1AdbSerial $Serial $adb
Write-Host ("ADB: " + $Serial) -ForegroundColor DarkGray
if (-not $WorkDir) { $WorkDir = Join-Path $env:TEMP "zd1-pc-transcode" }
New-Item -ItemType Directory -Force -Path $WorkDir | Out-Null
$saveDir = $WorkDir
if ($NoUpload) {
    $saveDir = $OutputDir
    if (-not $saveDir) {
        $saveDir = Join-Path ([Environment]::GetFolderPath('MyVideos')) 'ZD1'
        if (-not $saveDir -or $saveDir -eq 'ZD1') {
            $saveDir = Join-Path $env:USERPROFILE 'Videos\ZD1'
        }
    }
    New-Item -ItemType Directory -Force -Path $saveDir | Out-Null
}

$temp = $null
$out = $null
$progFile = $null
$ffLog = $null
$completed = $false
$usedEncoder = ""
$finalSize = 0L
$finalDuration = 0.0
$pushLog = Join-Path $WorkDir "push.log"

try {
# 1) login
$Password = Resolve-Zd1Password $Password
if (-not $Password) { throw "パスワードが入力されていません" }
try {
    $login = Invoke-Zd1 "POST" "/api/v1/auth/login" @{ password = $Password }
    $csrf = $login.csrfToken
    if (-not $csrf) { throw "ログインに失敗しました（CSRFトークンがありません）" }
    Save-Zd1Password $Password
} catch {
    $detail = $_.Exception.Message
    if ($_.ErrorDetails.Message) { $detail += " " + $_.ErrorDetails.Message }
    throw "ログインに失敗しました。URL・パスワード・Tailscale接続を確認してください。`n$detail"
}
Write-Host ("接続: " + $BaseUrl) -ForegroundColor DarkGray

# 2) select recording
$all = Invoke-Zd1 "GET" "/api/v1/recordings" $null
$candidates = @($all.recordings | Where-Object {
    $_.sizeBytes -gt 0 -and
    ($_.canRetry -or $_.status -in @("pending", "failed", "partial", "transcoding"))
})

if ($ListOnly) {
    try { [void][Zd1.Power]::SetThreadExecutionState([uint32]2147483648) } catch { }
    if ($candidates.Count -eq 0) { Write-Host "変換できる録画がありません。" }
    foreach ($r in $candidates) {
        Write-Host ("[{0}] {1}  {2}  {3}  {4}" -f (Get-StatusLabel $r.status), $r.id,
            (Format-Duration ($r.durationMs / 1000.0)), ([math]::Round($r.sizeBytes / 1MB, 1).ToString() + " MB"), $r.title)
    }
    exit 0
}

$recording = $null
if ($Id) {
    $recording = $all.recordings | Where-Object { $_.id -eq $Id } | Select-Object -First 1
    if (-not $recording) { throw "録画が見つかりません: $Id" }
} else {
    if ($candidates.Count -eq 0) { throw "変換できる録画がありません。PWAの録画一覧を確認してください。" }
    $recording = Select-Recording $candidates
    if (-not $recording) {
        try { [void][Zd1.Power]::SetThreadExecutionState([uint32]2147483648) } catch { }
        Write-Host "中止しました。"
        exit 0
    }
}
$Id = $recording.id
$temp = Join-Path $WorkDir "$Id.ts"
$out = Join-Path $saveDir "$Id.mp4"
$progFile = Join-Path $WorkDir "$Id.ffprogress"
$pushLog = Join-Path $WorkDir "$Id.push.log"
$pushErr = Join-Path $WorkDir "$Id.push.err.log"

$durationSec = 0.0
if ($recording.durationMs -gt 0) { $durationSec = [double]$recording.durationMs / 1000.0 }
$finalDuration = $durationSec

$existingMp4 = Test-Mp4 $out $durationSec
Initialize-Ui "ZD1 PC変換" ($recording.title + " (" + $Id + ")")
if ($NoUpload) {
    $script:Ui.Phases[2].Label = "アップロードなし"
    $script:Ui.Phases[3].Label = "PC保存"
}
} catch {
    try { [void][Zd1.Power]::SetThreadExecutionState([uint32]2147483648) } catch { }
    Write-Host ""
    Write-Host ("開始できません: " + $_.Exception.Message) -ForegroundColor Red
    exit 1
}

try {
    if (-not $PcManaged) {
        Set-PcMode $true
        $script:PcModeLast = [Environment]::TickCount
    }
    $script:PcModeReady = $true
    Touch-PcMode
    Set-External "start" "preparing" 0 "Windows PCで準備中" -Strict

    # ---------------------------------------------------------- 3) fetch
    if ($null -ne $existingMp4) {
        $finalSize = $existingMp4.Size
        $finalDuration = $existingMp4.DurationSec
        Complete-Phase 0 "既存MP4を再利用"
        Complete-Phase 1 ("既存MP4 ({0:N1} MB)" -f ($existingMp4.Size / 1MB))
        $usedEncoder = "existing"
    } else {
        Update-Phase 0 "running" 0 "サイズ確認中" -Force
        $merged = "files/staging/$Id/chunk_00000_merged.ts"
        $mergedInfo = (& $adb -s $Serial shell "run-as com.hakurei.zd1dvr ls $merged 2>/dev/null" 2>$null) -join "`n"
        $mergedExists = $mergedInfo -match 'chunk_00000_merged\.ts'
        $chunkInfo = (& $adb -s $Serial shell "run-as com.hakurei.zd1dvr ls files/staging/$Id/chunk_*.ts 2>/dev/null" 2>$null) -join "`n"
        $chunkExists = $chunkInfo -match 'chunk_'
        $totalBytes = 0L
        if ($mergedExists) {
            $sizeText = (& $adb -s $Serial shell "run-as com.hakurei.zd1dvr stat -c %s $merged" 2>$null) -join ""
            [void][int64]::TryParse($sizeText.Trim(), [ref]$totalBytes)
        }
        if ($totalBytes -le 0 -and $mergedExists -and (Test-Path $temp)) {
            $totalBytes = (Get-Item $temp).Length
        }
        if (-not $mergedExists -and -not $chunkExists -and
                (-not (Test-Path $temp) -or (Get-Item $temp).Length -le 0)) {
            throw "TT01にTSがありません: $merged"
        }
        if (-not $mergedExists -and $chunkExists -and (Test-Path $temp)) {
            # Concatenating live chunks cannot be resumed by byte offset.
            Remove-Item $temp -Force -ErrorAction SilentlyContinue
        }

        # toybox dd cannot seek beyond 2 GiB. Pull 16/32 MiB blocks up to
        # 2047 MiB, then read the remainder from that anchor sequentially.
        $threshold = [int64]2047 * 1MB
        $written = 0L
        if (Test-Path $temp) {
            $existing = (Get-Item $temp).Length
            if ($existing -gt 0 -and ($totalBytes -le 0 -or $existing -le $totalBytes)) {
                $written = [int64]$existing
                Update-Phase 0 "running" ([math]::Min(100, $written * 100 / [math]::Max(1, $totalBytes))) `
                    ("途中TSから再開: {0:N1} MB" -f ($written / 1MB)) -Force
            } else {
                Remove-Item $temp -Force
            }
        }
        if ($totalBytes -le 0 -or $written -lt $totalBytes) {
            if ($written -gt $threshold) { $written = $threshold }
            $aligned = [int64]([math]::Floor($written / 1MB) * 1MB)
            if ($written -ne $aligned) { $written = $aligned }
        }
        $file = [System.IO.File]::Open($temp, [System.IO.FileMode]::OpenOrCreate,
            [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
        $file.SetLength($written)
        $file.Position = $written
        $buffer = New-Object byte[] (4 * 1024 * 1024)
        $clock = [System.Diagnostics.Stopwatch]::StartNew()
        $lastPrint = -10.0
        $lastSend = -10.0
        $pct = 0
        try {
            do {
                $attempt = 0
                while ($true) {
                    $attempt++
                    $process = $null
                    try {
                        if ($totalBytes -gt $threshold -and $written -ge $threshold) {
                            $arguments = "-s `"$Serial`" exec-out `"run-as com.hakurei.zd1dvr dd if=$merged bs=1048576 skip=2047 2>/dev/null`""
                        } elseif ($totalBytes -gt 0) {
                            $skip = [int64][math]::Floor($written / 1MB)
                            $limit = [math]::Min($totalBytes, $threshold)
                            $count = [int][math]::Min($BlockMiB, [math]::Ceiling(($limit - $written) / 1MB))
                            $arguments = "-s `"$Serial`" exec-out `"run-as com.hakurei.zd1dvr dd if=$merged bs=1048576 skip=$skip count=$count 2>/dev/null`""
                        } else {
                            $arguments = "-s `"$Serial`" exec-out `"run-as com.hakurei.zd1dvr cat files/staging/$Id/chunk_*.ts`""
                        }
                        $psi = New-Object System.Diagnostics.ProcessStartInfo
                        $psi.FileName = $adb
                        $psi.Arguments = $arguments
                        $psi.UseShellExecute = $false
                        $psi.RedirectStandardOutput = $true
                        $psi.CreateNoWindow = $true
                        $process = [System.Diagnostics.Process]::Start($psi)
                        $blockRead = 0L
                        while ($true) {
                            $async = $process.StandardOutput.BaseStream.BeginRead($buffer, 0, $buffer.Length, $null, $null)
                            if (-not $async.AsyncWaitHandle.WaitOne(60000)) { throw "adbの応答が60秒止まりました" }
                            $read = $process.StandardOutput.BaseStream.EndRead($async)
                            if ($read -le 0) { break }
                            $file.Write($buffer, 0, $read)
                            $written += $read
                            $blockRead += $read
                            $elapsed = $clock.Elapsed.TotalSeconds
                            if ($elapsed - $lastPrint -ge 1.0) {
                                $lastPrint = $elapsed
                                $mb = $written / 1MB
                                $speed = if ($elapsed -gt 0) { $mb / $elapsed } else { 0 }
                                if ($totalBytes -gt 0) {
                                    $pct = [math]::Min(100, [math]::Floor($written * 100 / $totalBytes))
                                    Update-Phase 0 "running" $pct ("{0:N1}/{1:N1} MB ({2}%) {3:N1} MB/s" -f $mb, ($totalBytes / 1MB), [int]$pct, $speed)
                                } else {
                                    Update-Phase 0 "running" 0 ("{0:N1} MB {1:N1} MB/s" -f $mb, $speed)
                                }
                                if ($elapsed - $lastSend -ge 5.0) {
                                    $lastSend = $elapsed
                                    Set-External "progress" "ts_pull" ([int]$pct) ("TS取得 {0:N1} MB" -f $mb)
                                }
                            }
                        }
                        if (-not $process.WaitForExit(5000)) { throw "adbが終了しません" }
                        if ($process.ExitCode -ne 0) { throw "adbによるTS取得に失敗しました (exit=$($process.ExitCode))" }
                        if ($blockRead -le 0) { throw "TSの読み出しが途中で止まりました" }
                        $file.Flush($true)
                        break
                    } catch {
                        try { if ($process -and -not $process.HasExited) { $process.Kill() } } catch { }
                        $file.Flush($true)
                        if ($written -ge $threshold) { $aligned = $threshold }
                        else { $aligned = [int64]([math]::Floor($written / 1MB) * 1MB) }
                        if ($written -ne $aligned) {
                            $file.SetLength($aligned)
                            $file.Position = $aligned
                            $written = $aligned
                        }
                        if ($attempt -ge 3) { throw "TS取得を3回再試行しても失敗しました: $($_.Exception.Message)" }
                        Update-Phase 0 "retry" ([math]::Min(100, $written * 100 / [math]::Max(1, $totalBytes))) `
                            ("再試行 {0}/3: {1}" -f $attempt, $_.Exception.Message) -Force
                        # adb over Wi-Fi sometimes loses the transport for a few
                        # seconds. Reconnect before the next attempt.
                        try {
                            & $adb disconnect $Serial 2>$null | Out-Null
                            Start-Sleep -Milliseconds 500
                            & $adb connect $Serial 2>$null | Out-Null
                        } catch { }
                        Start-Sleep -Seconds 2
                    }
                }
                if ($totalBytes -le 0) { break }
            } while ($written -lt $totalBytes)
        } finally {
            $file.Close()
        }
        if (-not (Test-Path $temp) -or (Get-Item $temp).Length -le 0) { throw "TSを取得できませんでした" }
        if ($totalBytes -gt 0 -and $written -lt $totalBytes) {
            throw ("TSが不完全です ({0:N0} / {1:N0} bytes)" -f $written, $totalBytes)
        }
        Complete-Phase 0 ("{0:N2} GB" -f ((Get-Item $temp).Length / 1GB))
    }

    # ---------------------------------------------------------- 4) encode
    if (-not $completed -and $null -eq $existingMp4) {
        $useEncoder = $Encoder
        if ($useEncoder -eq "auto") { $useEncoder = "qsv" }
        $vfValue = "yadif=0:-1:0,scale=1280:720,fps=30,setsar=1,format=nv12"
        $qsvFullVf = "vpp_qsv=w=1280:h=720:deinterlace=2:framerate=30,setsar=1"

        function Get-VideoArgs([string]$codec) {
            switch ($codec) {
                "qsv" { @("-c:v", "h264_qsv", "-preset", "veryfast", "-b:v", "2M", "-maxrate", "2M", "-bufsize", "4M") }
                "nvenc" { @("-c:v", "h264_nvenc", "-preset", "p4", "-b:v", "2M", "-maxrate", "2M", "-bufsize", "4M") }
                "amf" { @("-c:v", "h264_amf", "-quality", "balanced", "-b:v", "2M", "-maxrate", "2M", "-bufsize", "4M") }
                default { @("-c:v", "libx264", "-preset", "veryfast", "-b:v", "2M", "-maxrate", "2M", "-bufsize", "4M") }
            }
        }

        function Invoke-Ffmpeg([string]$codec, [string]$mode, [string]$statusName) {
            if (Test-Path $out) { Remove-Item $out -Force }
            if (Test-Path $progFile) { Remove-Item $progFile -Force }
            $inputArgs = @()
            $filter = $vfValue
            if ($mode -eq "qsv-full") {
                $inputArgs = @("-hwaccel", "qsv", "-hwaccel_output_format", "qsv", "-c:v", "mpeg2_qsv")
                $filter = $qsvFullVf
            }
            $logLevel = if ($mode -eq "qsv-full") { "verbose" } else { "warning" }
            $ffArgs = @("-y", "-hide_banner", "-nostats", "-loglevel", $logLevel,
                "-err_detect", "ignore_err", "-fflags", "+discardcorrupt",
                "-progress", $progFile) + $inputArgs +
                @("-i", $temp, "-map", "0:v:0", "-map", "0:a:0?", "-vf", $filter) +
                (Get-VideoArgs $codec) +
                @("-c:a", "aac", "-b:a", "64k", "-max_muxing_queue_size", "4096", $out)
            $proc = Start-Process -FilePath $Ffmpeg -ArgumentList (Get-ArgLine $ffArgs) `
                -NoNewWindow -PassThru -RedirectStandardError $ffLog
            $lastSend = -10.0
            $clock = [System.Diagnostics.Stopwatch]::StartNew()
            while (-not $proc.HasExited) {
                Start-Sleep -Milliseconds 700
                $encodedSec = Get-ProgressSeconds $progFile
                $percent = 0
                if ($durationSec -gt 0) {
                    $percent = [math]::Min(99, [math]::Floor($encodedSec * 100 / $durationSec))
                }
                if ($clock.Elapsed.TotalSeconds - $lastSend -ge 4.0) {
                    $lastSend = $clock.Elapsed.TotalSeconds
                    if ($durationSec -gt 0) {
                        $eta = if ($percent -gt 0) { Format-Duration (($durationSec - $encodedSec) / [math]::Max(0.01, $encodedSec / $clock.Elapsed.TotalSeconds)) } else { "-" }
                        Update-Phase 1 "running" $percent ("{0}% {1:N2}x 残り {2}" -f [int]$percent,
                            ($encodedSec / [math]::Max(0.01, $clock.Elapsed.TotalSeconds)), $eta)
                        Set-External "progress" "ffmpeg" ([int]$percent) ("エンコード {0}%" -f [int]$percent) $statusName
                    } else {
                        Update-Phase 1 "running" 0 ("変換中 {0}秒" -f $encodedSec)
                        Set-External "progress" "ffmpeg" 0 "エンコード中" $statusName
                    }
                }
            }
            $proc.WaitForExit()
            return $proc.ExitCode
        }

        $attempts = @()
        if ($useEncoder -eq "qsv") {
            $attempts += @{ codec = "qsv"; mode = "qsv-full"; status = "qsv-full"; label = "Intel QSV フルGPU" }
            $attempts += @{ codec = "qsv"; mode = "software"; status = "qsv"; label = "Intel QSV エンコード (CPUデコード)" }
        } else {
            $attempts += @{ codec = $useEncoder; mode = "software"; status = $useEncoder; label = $useEncoder }
        }
        if ($Encoder -eq "auto" -and $useEncoder -ne "libx264") {
            $attempts += @{ codec = "libx264"; mode = "software"; status = "libx264"; label = "libx264 (CPU)" }
        }

        $accepted = $false
        $code = 1
        for ($i = 0; $i -lt $attempts.Count; $i++) {
            $attempt = $attempts[$i]
            $ffLog = Join-Path $WorkDir ("{0}.{1}.ffmpeg.log" -f $Id, $attempt.status)
            Write-Status ("エンコード: " + $attempt.label)
            Update-Phase 1 "running" 0 ("試行: " + $attempt.label) -Force
            $code = Invoke-Ffmpeg $attempt.codec $attempt.mode $attempt.status
            $valid = Test-Mp4 $out $durationSec
            if ($null -ne $valid) {
                $usedEncoder = $attempt.status
                $accepted = $true
                if ($code -ne 0) {
                    Write-Status ("終端エラーを無視して有効なMP4を使用: " + $attempt.label)
                }
                break
            }
            if ($i -lt $attempts.Count - 1) {
                Write-Status ($attempt.label + " に失敗しました。次の方式で再試行します。")
                Start-Sleep -Seconds 1
            }
        }
        if (-not $accepted) {
            if (Test-Path $ffLog) {
                Write-Status ("エラー: " + ((Get-Content $ffLog -Tail 1) -join " "))
            }
            throw "ffmpegが失敗しました (exit=$code)"
        }

        Update-Phase 1 "running" 99 "faststart を適用中" -Force
        $fast = Join-Path $WorkDir "$Id.fast.mp4"
        Remove-Item $fast -Force -ErrorAction SilentlyContinue
        & $Ffmpeg -y -hide_banner -loglevel error -i $out -c copy -movflags +faststart $fast 2>$null
        if ($LASTEXITCODE -eq 0 -and (Test-Path $fast) -and (Get-Item $fast).Length -gt 1MB) {
            Remove-Item $out -Force -ErrorAction SilentlyContinue
            Move-Item $fast $out -Force
        }
        $verified = Test-Mp4 $out $durationSec
        if ($null -eq $verified) { throw "変換後のMP4を検証できません" }
        $finalSize = $verified.Size
        $finalDuration = $verified.DurationSec
        Complete-Phase 1 ("{0:N1} MB / {1} / {2}" -f ($verified.Size / 1MB), (Format-Duration $verified.DurationSec), $usedEncoder)
        Set-External "progress" "ffmpeg" 100 "エンコード完了" $usedEncoder
    }

    if ($NoUpload) {
        # Keep the verified MP4 on the PC. No adb push and no /finalize.
        Complete-Phase 2 ("アップロードなし ({0:N1} MB)" -f ((Get-Item $out).Length / 1MB))
        Complete-Phase 3 "PCに保存"
        $script:LocalSavedPath = $out
        Set-External "progress" "done" 100 ("PCに保存しました: " + $out) $usedEncoder
        $completed = $true
    } else {
    # ---------------------------------------------------------- 5) upload
    $localSize = (Get-Item $out).Length
    $remoteTmp = "/data/local/tmp/$Id.mp4"
    $remoteMp4 = "files/recordings/$Id.mp4"
    Update-Phase 2 "running" 0 "TT01へ転送中" -Force
    & $adb -s $Serial shell "rm -f $remoteTmp" 2>$null | Out-Null
    Remove-Item $pushLog -Force -ErrorAction SilentlyContinue
    $pushArgs = Get-ArgLine @("-s", $Serial, "push", $out, $remoteTmp)
    Remove-Item $pushErr -Force -ErrorAction SilentlyContinue
    $push = Start-Process -FilePath $adb -ArgumentList $pushArgs -NoNewWindow -PassThru `
        -RedirectStandardOutput $pushLog -RedirectStandardError $pushErr
    $lastSend = -10.0
    $lastSize = 0L
    $lastGrowth = 0.0
    $clock = [System.Diagnostics.Stopwatch]::StartNew()
    while (-not $push.HasExited) {
        Start-Sleep -Milliseconds 800
        $remoteSize = Get-RemoteSize $remoteTmp
        if ($remoteSize -gt $lastSize) {
            $lastSize = $remoteSize
            $lastGrowth = $clock.Elapsed.TotalSeconds
        } elseif ($clock.Elapsed.TotalSeconds - $lastGrowth -gt 120) {
            try { $push.Kill() } catch { }
            throw "MP4転送が120秒間進みませんでした"
        }
        $pct = [math]::Min(95, [math]::Floor($remoteSize * 95 / [math]::Max(1, $localSize)))
        $mb = $remoteSize / 1MB
        $speed = if ($clock.Elapsed.TotalSeconds -gt 0) { $mb / $clock.Elapsed.TotalSeconds } else { 0 }
        Update-Phase 2 "running" $pct ("{0:N1}/{1:N1} MB {2:N1} MB/s" -f $mb, ($localSize / 1MB), $speed)
        if ($clock.Elapsed.TotalSeconds - $lastSend -ge 5.0) {
            $lastSend = $clock.Elapsed.TotalSeconds
            Set-External "progress" "push" ([int]$pct) ("TT01へコピー {0:N1} MB" -f $mb) $usedEncoder
        }
    }
    $push.WaitForExit()
    # Start-Process can leave ExitCode null on some Windows PowerShell
    # versions. The remote file size is the reliable success check.
    $remoteSize = 0L
    for ($i = 0; $i -lt 5; $i++) {
        $remoteSize = Get-RemoteSize $remoteTmp
        if ($remoteSize -eq $localSize) { break }
        Start-Sleep -Seconds 1
    }
    if ($remoteSize -ne $localSize) {
        throw ("MP4の転送に失敗しました ({0} / {1} bytes)" -f $remoteSize, $localSize)
    }
    Update-Phase 2 "running" 97 "録画フォルダへ配置中" -Force
    & $adb -s $Serial shell "run-as com.hakurei.zd1dvr cp $remoteTmp $remoteMp4; run-as com.hakurei.zd1dvr chmod 600 $remoteMp4" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "MP4の配置に失敗しました" }
    & $adb -s $Serial shell "rm -f $remoteTmp" 2>$null
    Complete-Phase 2 ("{0:N1} MB" -f ($localSize / 1MB))
    Set-External "progress" "push" 100 "TT01へのコピー完了" $usedEncoder

    # ---------------------------------------------------------- 6) finalize
    Update-Phase 3 "running" 50 "サムネイルとメタデータを作成中" -Force
    Set-External "progress" "finalize" 99 "サムネイルとメタデータを作成中" $usedEncoder
    $result = Invoke-Zd1 "POST" "/api/v1/recordings/$([uri]::EscapeDataString($Id))/finalize" $null
    if ($result.status -ne "completed") { throw ("完了処理に失敗しました: " + $result.status) }
    $finalSize = $result.sizeBytes
    Complete-Phase 3 ("{0:N1} MB" -f ($result.sizeBytes / 1MB))
    $completed = $true
    }
} catch {
    if ($null -ne $script:Ui) {
        $current = 0
        for ($i = 0; $i -lt $script:Ui.Phases.Count; $i++) {
            if ($script:Ui.Phases[$i].State -eq "running" -or $script:Ui.Phases[$i].State -eq "retry") { $current = $i }
        }
        Update-Phase $current "error" $script:Ui.Phases[$current].Pct $_.Exception.Message -Force
    }
    $script:LastError = $_.Exception.Message
} finally {
    $script:PcModeReady = $false
    if (-not $PcManaged) { Set-PcMode $false }
    try { [void][Zd1.Power]::SetThreadExecutionState([uint32]2147483648) } catch { }
    Close-Ui

    if (-not $completed) {
        Set-External "stop" "failed" 0 "Windowsでの変換を中断しました"
        Remove-Item $progFile -Force -ErrorAction SilentlyContinue
        $keptMp4 = $false
        if ($out -and (Test-Path $out) -and $null -ne (Test-Mp4 $out $durationSec)) {
            $keptMp4 = $true
            $verified = Test-Mp4 $out $durationSec
            $finalSize = $verified.Size
            $finalDuration = $verified.DurationSec
        } else {
            Remove-Item $out -Force -ErrorAction SilentlyContinue
        }
        Write-Host ""
        Write-Host "変換は完了していません。" -ForegroundColor Red
        if ($script:LastError) { Write-Host ("エラー: " + $script:LastError) -ForegroundColor Red }
        if ($keptMp4) {
            Write-Host ("検証済みMP4を保持しました: {0} ({1:N1} MB)" -f $out, ($finalSize / 1MB)) -ForegroundColor Yellow
            Write-Host "同じコマンドを再実行すると、取得・エンコードを省略して再開します。" -ForegroundColor Yellow
        }
        if ($temp -and (Test-Path $temp) -and (Get-Item $temp).Length -gt 0) {
            Write-Host ("取得済みTSを保持しました: {0} ({1:N2} GB)" -f $temp, ((Get-Item $temp).Length / 1GB)) -ForegroundColor Yellow
            Write-Host "同じコマンドを再実行すると、続きから取得します。" -ForegroundColor Yellow
        }
        exit 1
    } else {
        Write-Host ""
        if ($NoUpload) {
            try { Set-External "stop" "done" 100 "PCに保存しました（アップロードなし）" $usedEncoder } catch { }
            Write-Host "完了しました（アップロードなし）。" -ForegroundColor Green
            Write-Host ("MP4: {0:N1} MB / {1} / {2}" -f ($finalSize / 1MB), (Format-Duration $finalDuration), $usedEncoder) -ForegroundColor Green
            Write-Host ("PCに保存しました: " + $out) -ForegroundColor Green
            if (-not $KeepTemp) {
                Remove-Item $temp, $progFile -Force -ErrorAction SilentlyContinue
            }
        } else {
            Write-Host "完了しました。" -ForegroundColor Green
            Write-Host ("MP4: {0:N1} MB / {1} / {2}" -f ($finalSize / 1MB), (Format-Duration $finalDuration), $usedEncoder) -ForegroundColor Green
            Write-Host "PWAの録画一覧を更新すると再生できます。" -ForegroundColor Green
            if (-not $KeepTemp) {
                Remove-Item $temp, $out, $progFile -Force -ErrorAction SilentlyContinue
            }
        }
    }
}

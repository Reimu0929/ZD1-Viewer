param(
    [Parameter(Mandatory = $true)][string]$Test,
    [int]$Runs = 2,
    [string]$OutFile = "",
    [int]$TimeoutSec = 300,
    [string]$Serial = "192.168.0.250:5555"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = if ($env:ANDROID_SDK_ROOT) {
    $env:ANDROID_SDK_ROOT
} elseif ($env:ANDROID_HOME) {
    $env:ANDROID_HOME
} else {
    Join-Path $env:LOCALAPPDATA "Android\Sdk"
}
$adb = Join-Path $sdk "platform-tools\adb.exe"
$reportPath = "/sdcard/Android/data/com.hakurei.zd1bench/files/bench-report.txt"

if (-not (Test-Path $adb)) { throw "adb not found: $adb" }

$lines = & $adb devices -l
$target = $null
foreach ($line in $lines) {
    if ($line -match '^(\S+)\s+device\b.*\bmodel:TT01\b') {
        if (-not $Serial -or $Matches[1] -eq $Serial) { $target = $Matches[1]; break }
    }
}
if (-not $target) {
    throw "No authorized TT01 device at $Serial. Refusing to touch other devices."
}

Write-Host "TT01: $target"
Write-Host "Test: $Test x$Runs"

& $adb -s $target shell am force-stop com.hakurei.zd1bench | Out-Null
Start-Sleep -Seconds 5
& $adb -s $target shell rm -f $reportPath | Out-Null
& $adb -s $target shell am start -n com.hakurei.zd1bench/.MainActivity `
    --es test $Test --ei runs $Runs --ez autoFinish true | Out-Null

$deadline = (Get-Date).AddSeconds($TimeoutSec)
$report = ""
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 3
    $text = & $adb -s $target shell cat $reportPath 2>$null
    if ($text) {
        $report = ($text -join "`n")
        if ($report -match '(?m)^DONE\s*$') { break }
    }
}

if ($report -notmatch '(?m)^DONE\s*$') {
    throw "Timed out waiting for report ($Test x$Runs)"
}

if (-not $OutFile) { $OutFile = Join-Path $root "bench-report-$Test.txt" }
$report | Out-File -FilePath $OutFile -Encoding UTF8
Write-Host "Report: $OutFile"
Write-Host ""
Write-Host $report

param(
    [string]$CoaxSource = "C:\Users\Hakurei\Documents\ZD1\third_party\coax-main",
    [string]$GoRoot = "C:\Users\Hakurei\Documents\ZD1\third_party\go",
    [string]$Output = "C:\Users\Hakurei\Documents\ZD1\diag-app\bin\armeabi-v7a\libcoaxd.so"
)

$ErrorActionPreference = "Stop"

$go = Join-Path $GoRoot "bin\go.exe"
if (-not (Test-Path $go)) {
    throw "Go not found: $go"
}
if (-not (Test-Path $CoaxSource)) {
    throw "coax source not found: $CoaxSource"
}

$env:GOROOT = $GoRoot
$env:Path = "$GoRoot\bin;$env:Path"
$env:GOOS = "linux"
$env:GOARCH = "arm"
$env:GOARM = "7"
$env:CGO_ENABLED = "0"

New-Item -ItemType Directory -Force -Path (Split-Path -Parent $Output) | Out-Null
Push-Location $CoaxSource
try {
    & $go build -trimpath -ldflags "-s -w -X main.version=0.1.5" -o $Output .\cmd\coaxd
    if ($LASTEXITCODE -ne 0) {
        throw "coaxd build failed"
    }
} finally {
    Pop-Location
}

Get-Item $Output | Select-Object FullName, Length

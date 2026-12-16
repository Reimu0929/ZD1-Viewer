param(
    [string]$InputPath = "diag-app\sample_clear_b25.ts",
    [string]$OutputPath = ".\out\sanitized-test.ts",
    [int]$ServiceId = 3088
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$server = $root
$project = Split-Path -Parent $server
if (-not [System.IO.Path]::IsPathRooted($InputPath)) {
    $InputPath = Join-Path $project $InputPath
}
if (-not [System.IO.Path]::IsPathRooted($OutputPath)) {
    $OutputPath = Join-Path $root $OutputPath
}
$jdk = "C:\Users\Hakurei\.jdks\jbr-21.0.11"
$javac = Join-Path $jdk "bin\javac.exe"
$java = Join-Path $jdk "bin\java.exe"
if (-not (Test-Path $javac)) {
    throw "JDK not found: $jdk"
}

$build = Join-Path $root "build"
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $build, (Split-Path $OutputPath) | Out-Null

& $javac -encoding UTF-8 -d $build `
    (Join-Path $server "src\com\hakurei\zd1dvr\TsSanitizer.java") `
    (Join-Path $server "src\com\hakurei\zd1dvr\Models.java") `
    (Join-Path $root "test\EventLog.java") `
    (Join-Path $root "test\SanTest.java")
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

& $java -cp $build com.hakurei.zd1dvr.SanTest $InputPath $OutputPath $ServiceId
if ($LASTEXITCODE -ne 0) { throw "SanTest failed" }

$ffprobe = Join-Path $project "third_party\ffmpeg\ffmpeg-9.1-essentials_build\bin\ffprobe.exe"
if (Test-Path $ffprobe) {
    & $ffprobe -v error -show_entries program=program_id,program_num:stream=codec_name,codec_type -of json $OutputPath
}

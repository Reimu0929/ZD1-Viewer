param(
    [string]$InputPath = "diag-app\sample_clear_b25.ts",
    [int]$Limit = 25
)

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$project = Split-Path -Parent $root
if (-not [System.IO.Path]::IsPathRooted($InputPath)) {
    $InputPath = Join-Path $project $InputPath
}
$jdk = "C:\Users\Hakurei\.jdks\jbr-21.0.11"
$javac = Join-Path $jdk "bin\javac.exe"
$java = Join-Path $jdk "bin\java.exe"
if (-not (Test-Path $javac)) {
    $jdk = $env:JAVA_HOME
    $javac = Join-Path $jdk "bin\javac.exe"
    $java = Join-Path $jdk "bin\java.exe"
}
if (-not (Test-Path $javac)) { throw "JDK with javac not found" }

$build = Join-Path $root "build\epg-test"
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $build | Out-Null

& $javac -encoding UTF-8 -d $build `
    (Join-Path $root "src\com\hakurei\zd1dvr\AribText.java") `
    (Join-Path $root "src\com\hakurei\zd1dvr\EitParser.java") `
    (Join-Path $root "src\com\hakurei\zd1dvr\Models.java") `
    (Join-Path $root "test\com\hakurei\zd1dvr\EpgDump.java") `
    (Join-Path $root "test\com\hakurei\zd1dvr\ChunkTest.java")
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

& $java -cp $build com.hakurei.zd1dvr.EpgDump $InputPath $Limit
if ($LASTEXITCODE -ne 0) { throw "EpgDump failed" }

# A stream read can split a TS packet: the parser must keep the remainder.
& $java -cp $build com.hakurei.zd1dvr.ChunkTest $InputPath 1000
if ($LASTEXITCODE -ne 0) { throw "ChunkTest failed" }

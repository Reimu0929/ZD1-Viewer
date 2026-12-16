param(
    [string]$Ndk = "C:\Users\Hakurei\Documents\ZD1\third_party\android-ndk-r27d",
    [string]$Libaribb25 = "C:\Users\Hakurei\Documents\ZD1\third_party\libaribb25-master",
    [string]$Native = "C:\Users\Hakurei\Documents\ZD1\native",
    [string]$Output = "C:\Users\Hakurei\Documents\ZD1\third_party\b25-armv7"
)

$ErrorActionPreference = "Stop"

$bin = Join-Path $Ndk "toolchains\llvm\prebuilt\windows-x86_64\bin"
$cc = Join-Path $bin "armv7a-linux-androideabi26-clang.cmd"
$cxx = Join-Path $bin "armv7a-linux-androideabi26-clang++.cmd"
if (-not (Test-Path $cc)) { throw "NDK clang not found: $cc" }
if (-not (Test-Path $cxx)) { throw "NDK clang++ not found: $cxx" }

$build = Join-Path $Native "build"
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $build | Out-Null

$common = @(
    "-O2",
    "-fPIE",
    "-D_LARGEFILE_SOURCE",
    "-D_FILE_OFFSET_BITS=64",
    "-DENABLE_ARIB_STREAM_TEST",
    "-I$(Join-Path $Libaribb25 'aribb25')",
    "-I$(Join-Path $Native 'include')"
)

$cSources = @(
    (Join-Path $Libaribb25 "aribb25\arib_std_b25.c"),
    (Join-Path $Libaribb25 "aribb25\b_cas_card.c"),
    (Join-Path $Libaribb25 "aribb25\ts_section_parser.c"),
    (Join-Path $Libaribb25 "aribb25\td.c"),
    (Join-Path $Native "winscard_coax.c")
)

$objects = @()
foreach ($source in $cSources) {
    $name = [System.IO.Path]::GetFileNameWithoutExtension($source)
    $object = Join-Path $build "$name.o"
    Write-Host "CC $source"
    & $cc @common -c $source -o $object
    if ($LASTEXITCODE -ne 0) { throw "compile failed: $source" }
    $objects += $object
}

$cppSource = Join-Path $Libaribb25 "aribb25\multi2.cc"
$cppObject = Join-Path $build "multi2.o"
Write-Host "CXX $cppSource"
& $cxx @common -std=c++17 -c $cppSource -o $cppObject
if ($LASTEXITCODE -ne 0) { throw "C++ compile failed: $cppSource" }
$objects += $cppObject

Write-Host "LINK $Output"
& $cxx -pie -static-libstdc++ -o $Output @objects -lm
if ($LASTEXITCODE -ne 0) { throw "link failed" }

Get-Item $Output | Select-Object FullName,Length

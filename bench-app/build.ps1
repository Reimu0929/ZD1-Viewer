param(
    [switch]$Install,
    [string]$Serial,
    [switch]$Uninstall,
    [string]$Test,
    [int]$Runs = 0,
    [switch]$AutoFinish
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

$jdkCandidates = @(
    "C:\Users\Hakurei\.jdks\jbr-21.0.11",
    $env:JAVA_HOME,
    "C:\Program Files\Java\jdk-27.0.1.1"
)
$jdk = $null
foreach ($candidate in $jdkCandidates) {
    if ($candidate -and (Test-Path (Join-Path $candidate "bin\javac.exe"))) {
        $jdk = $candidate
        break
    }
}
if (-not $jdk) {
    throw "JDK with javac not found. Set JAVA_HOME or update `$jdkCandidates."
}

$javac = Join-Path $jdk "bin\javac.exe"
$keytool = Join-Path $jdk "bin\keytool.exe"

$platform = Join-Path $sdk "platforms\android-34\android.jar"
$buildTools = Join-Path $sdk "build-tools\36.0.0"
$aapt = Join-Path $buildTools "aapt.exe"
$d8 = Join-Path $buildTools "d8.bat"
$zipalign = Join-Path $buildTools "zipalign.exe"
$apksigner = Join-Path $buildTools "apksigner.bat"
$adb = Join-Path $sdk "platform-tools\adb.exe"
$ndk = Join-Path (Split-Path -Parent $root) "third_party\android-ndk-r27d"
$cc = Join-Path $ndk "toolchains\llvm\prebuilt\windows-x86_64\bin\armv7a-linux-androideabi26-clang.cmd"
$scalerSrc = Join-Path $root "jni\bench_scaler.c"
$scalerOut = Join-Path $root "bin\armeabi-v7a\libbenchscaler.so"

foreach ($tool in @($platform, $aapt, $d8, $zipalign, $apksigner)) {
    if (-not (Test-Path $tool)) {
        throw "Required SDK tool not found: $tool"
    }
}

$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;$buildTools;$sdk\platform-tools;$env:Path"

$build = Join-Path $root "build"
$classes = Join-Path $build "classes"
$dex = Join-Path $build "dex"
$apkDir = Join-Path $build "apk"
$outDir = Join-Path $root "out"
$keystoreDir = Join-Path $root "keystore"

if (Test-Path $build) {
    Remove-Item $build -Recurse -Force
}
New-Item -ItemType Directory -Force -Path $classes, $dex, $apkDir, $outDir, $keystoreDir | Out-Null

$unaligned = Join-Path $apkDir "app-unaligned.apk"
$aligned = Join-Path $apkDir "app-aligned.apk"
$classesDex = Join-Path $dex "classes.dex"
$output = Join-Path $outDir "zd1-bench.apk"

# Reuse the diagnostic APK's debug key so both apps can live side by side.
$sharedKeystore = Join-Path (Split-Path -Parent $root) "diag-app\keystore\debug.keystore"
$keystore = if (Test-Path $sharedKeystore) { $sharedKeystore } else { Join-Path $keystoreDir "debug.keystore" }

Write-Host "[1/6] aapt package"
& $aapt package -f -M (Join-Path $root "AndroidManifest.xml") -I $platform -F $unaligned
if ($LASTEXITCODE -ne 0) { throw "aapt package failed" }

Write-Host "[2/6] javac"
$sources = Get-ChildItem -Path (Join-Path $root "src") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
& $javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -classpath $platform -d $classes $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[3/6] d8"
$classFiles = Get-ChildItem -Path $classes -Recurse -Filter "*.class" | ForEach-Object { $_.FullName }
& $d8 --lib $platform --min-api 26 --output $dex $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[4/6] add classes.dex + native scaler"
Copy-Item $classesDex (Join-Path $apkDir "classes.dex") -Force
$addFiles = @("classes.dex")
$haveScaler = $false
if (Test-Path $cc) {
    New-Item -ItemType Directory -Force -Path (Split-Path $scalerOut) | Out-Null
    Write-Host "CC $scalerSrc"
    & $cc -O3 -mfpu=neon -fPIC -shared -o $scalerOut $scalerSrc
    if ($LASTEXITCODE -ne 0) { throw "native scaler compile failed" }
    $nativeDir = Join-Path $apkDir "lib\armeabi-v7a"
    New-Item -ItemType Directory -Force -Path $nativeDir | Out-Null
    Copy-Item $scalerOut (Join-Path $nativeDir "libbenchscaler.so") -Force
    $addFiles += "lib/armeabi-v7a/libbenchscaler.so"
    $haveScaler = $true
} else {
    Write-Warning "NDK clang not found; native scaler will be skipped (Java fallback)."
}
Push-Location $apkDir
try {
    & $aapt add $unaligned @addFiles
    if ($LASTEXITCODE -ne 0) { throw "aapt add failed" }
} finally {
    Pop-Location
}

Write-Host "[5/6] zipalign + keystore"
& $zipalign -f 4 $unaligned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

if (-not (Test-Path $keystore)) {
    & $keytool -genkeypair -v `
        -keystore $keystore `
        -storepass android `
        -alias androiddebugkey `
        -keypass android `
        -dname "CN=Android Debug,O=Android,C=US" `
        -keyalg RSA `
        -keysize 2048 `
        -validity 10000
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

Write-Host "[6/6] apksigner"
& $apksigner sign `
    --ks $keystore `
    --ks-pass pass:android `
    --key-pass pass:android `
    --out $output `
    $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& $apksigner verify --verbose $output
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

& $aapt dump badging $output | Select-Object -First 6

Write-Host ""
Write-Host "APK: $output"

function Resolve-Tt01Serial {
    param([string]$Requested)

    $lines = & $adb devices -l
    $tt01Serials = @()
    foreach ($line in $lines) {
        if ($line -match '^(\S+)\s+device\b.*\bmodel:TT01\b') {
            $tt01Serials += $Matches[1]
        }
    }

    if ($Requested) {
        if ($tt01Serials -notcontains $Requested) {
            throw "Serial '$Requested' is not an authorized TT01 device. Refusing to touch it. Found TT01: $($tt01Serials -join ', ')"
        }
        return $Requested
    }

    if ($tt01Serials.Count -eq 0) {
        throw "No authorized TT01 device found. Xperia and other devices are ignored. Connect ADB and retry."
    }
    if ($tt01Serials.Count -gt 1) {
        throw "Multiple TT01 devices found: $($tt01Serials -join ', '). Use -Serial."
    }
    return $tt01Serials[0]
}

if ($Install) {
    if (-not (Test-Path $adb)) {
        throw "adb not found: $adb"
    }

    $target = Resolve-Tt01Serial -Requested $Serial
    Write-Host "Target TT01 only: $target"

    if ($Uninstall) {
        Write-Host "Uninstalling com.hakurei.zd1bench from TT01 only..."
        & $adb -s $target uninstall com.hakurei.zd1bench
    }

    Write-Host "Installing to TT01 only..."
    & $adb -s $target install -r $output
    if ($LASTEXITCODE -ne 0) {
        throw "adb install failed. If signatures differ, run: .\build.ps1 -Install -Uninstall"
    }

    $amArgs = @("-s", $target, "shell", "am", "start", "-n", "com.hakurei.zd1bench/.MainActivity")
    if ($Test) {
        $amArgs += @("--es", "test", $Test)
    }
    if ($Runs -gt 0) {
        $amArgs += @("--ei", "runs", "$Runs")
    }
    if ($AutoFinish) {
        $amArgs += @("--ez", "autoFinish", "true")
    }
    & $adb @amArgs
    Write-Host "Launched on TT01: $target"

    Write-Host ""
    Write-Host "Push sample:"
    Write-Host "  adb -s $target push .\sample_clear.ts /sdcard/Android/data/com.hakurei.zd1bench/files/sample_clear.ts"
    Write-Host "Pull report:"
    Write-Host "  adb -s $target pull /sdcard/Android/data/com.hakurei.zd1bench/files/bench-report.txt"
}

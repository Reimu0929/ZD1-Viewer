param(
    [switch]$Install,
    [string]$Serial,
    [switch]$Uninstall
)

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent $root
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
$ndk = Join-Path $projectRoot "third_party\android-ndk-r27d"
$cc = Join-Path $ndk "toolchains\llvm\prebuilt\windows-x86_64\bin\armv7a-linux-androideabi26-clang.cmd"

foreach ($tool in @($platform, $aapt, $d8, $zipalign, $apksigner)) {
    if (-not (Test-Path $tool)) {
        throw "Required SDK tool not found: $tool"
    }
}

$nativeSource = Join-Path $projectRoot "diag-app\bin\armeabi-v7a"
foreach ($name in @("libcoaxd.so", "libcoax.so", "libb25.so")) {
    $path = Join-Path $nativeSource $name
    if (-not (Test-Path $path)) {
        throw "Native helper not found: $path"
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

# Copy the PWA shell into APK assets.
$assets = Join-Path $root "assets"
if (Test-Path $assets) {
    Remove-Item $assets -Recurse -Force
}
New-Item -ItemType Directory -Force -Path (Join-Path $assets "webui") | Out-Null
Copy-Item (Join-Path $projectRoot "webui\*") (Join-Path $assets "webui") -Recurse -Force

$unaligned = Join-Path $apkDir "app-unaligned.apk"
$aligned = Join-Path $apkDir "app-aligned.apk"
$classesDex = Join-Path $dex "classes.dex"
$output = Join-Path $outDir "zd1-dvr.apk"

$sharedKeystore = Join-Path $projectRoot "diag-app\keystore\debug.keystore"
$keystore = if (Test-Path $sharedKeystore) { $sharedKeystore } else { Join-Path $keystoreDir "debug.keystore" }

Write-Host "[1/7] aapt package"
& $aapt package -f -M (Join-Path $root "AndroidManifest.xml") -S (Join-Path $root "res") -A $assets -I $platform -F $unaligned
if ($LASTEXITCODE -ne 0) { throw "aapt package failed" }

Write-Host "[2/7] javac"
$sources = Get-ChildItem -Path (Join-Path $root "src") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
& $javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -classpath $platform -d $classes $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[3/7] d8"
$classList = Join-Path $build "classlist.txt"
Get-ChildItem -Path $classes -Recurse -Filter "*.class" | ForEach-Object { $_.FullName } |
    Set-Content -Path $classList -Encoding ASCII
& $d8 --lib $platform --min-api 26 --output $dex "@$classList"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[4/7] native scaler"
$scalerOut = Join-Path $root "bin\armeabi-v7a\libzd1scaler.so"
New-Item -ItemType Directory -Force -Path (Split-Path $scalerOut) | Out-Null
if (Test-Path $cc) {
    & $cc -O3 -mfpu=neon -fPIC -shared -o $scalerOut (Join-Path $root "jni\zd1_scaler.c")
    if ($LASTEXITCODE -ne 0) { throw "native scaler compile failed" }
} else {
    Write-Warning "NDK clang not found; native scaler skipped (Java fallback)."
}

Write-Host "[5/7] add classes.dex + native helpers"
Copy-Item $classesDex (Join-Path $apkDir "classes.dex") -Force
$nativeDir = Join-Path $apkDir "lib\armeabi-v7a"
New-Item -ItemType Directory -Force -Path $nativeDir | Out-Null
$addFiles = @("classes.dex")
foreach ($name in @("libcoaxd.so", "libcoax.so", "libb25.so")) {
    Copy-Item (Join-Path $nativeSource $name) (Join-Path $nativeDir $name) -Force
    $addFiles += "lib/armeabi-v7a/$name"
}
if (Test-Path $scalerOut) {
    Copy-Item $scalerOut (Join-Path $nativeDir "libzd1scaler.so") -Force
    $addFiles += "lib/armeabi-v7a/libzd1scaler.so"
}
Push-Location $apkDir
try {
    & $aapt add $unaligned @addFiles
    if ($LASTEXITCODE -ne 0) { throw "aapt add failed" }
} finally {
    Pop-Location
}

Write-Host "[6/7] zipalign + keystore"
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

Write-Host "[7/7] apksigner"
& $apksigner sign `
    --ks $keystore `
    --ks-pass pass:android `
    --key-pass pass:android `
    --out $output `
    $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& $apksigner verify --verbose $output
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

& $aapt dump badging $output | Select-Object -First 8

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
        Write-Host "Uninstalling com.hakurei.zd1dvr from TT01 only..."
        & $adb -s $target uninstall com.hakurei.zd1dvr
    }

    Write-Host "Installing to TT01 only..."
    & $adb -s $target install -r $output
    if ($LASTEXITCODE -ne 0) {
        throw "adb install failed. If signatures differ, run: .\build.ps1 -Install -Uninstall"
    }

    & $adb -s $target shell am start -n "com.hakurei.zd1dvr/.MainActivity"
    Write-Host "Launched on TT01: $target"
}

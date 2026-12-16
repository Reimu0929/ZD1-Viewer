# Shared helpers for ZD1 PC transcoding scripts (Windows PowerShell 5.1+).

function Get-Zd1CredentialPath {
    $dir = Join-Path $env:APPDATA "ZD1"
    return (Join-Path $dir "pc-password.dat")
}

function Save-Zd1Password([string]$Password) {
    if (-not $Password) { return }
    try {
        $dir = Join-Path $env:APPDATA "ZD1"
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        $secure = ConvertTo-SecureString -String $Password -AsPlainText -Force
        $cipher = ConvertFrom-SecureString $secure
        [IO.File]::WriteAllText((Join-Path $dir "pc-password.dat"), $cipher,
            (New-Object System.Text.UTF8Encoding($false)))
    } catch { }
}

function Get-Zd1SavedPassword {
    try {
        $path = Get-Zd1CredentialPath
        if (-not (Test-Path $path)) { return "" }
        $cipher = ([IO.File]::ReadAllText($path)).Trim()
        if (-not $cipher) { return "" }
        $secure = ConvertTo-SecureString $cipher
        $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
        try { return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
        finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
    } catch { return "" }
}

function Read-Zd1PasswordFromPrompt {
    if ([Console]::IsInputRedirected) {
        return (Read-Host "ZD1のパスワード")
    }
    $secure = Read-Host "ZD1のパスワード（初回のみ。次回から保存します）" -AsSecureString
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}

function Resolve-Zd1Password([string]$Supplied) {
    if ($Supplied) { return $Supplied }
    $saved = Get-Zd1SavedPassword
    if ($saved) { return $saved }
    return (Read-Zd1PasswordFromPrompt)
}

function Test-Zd1Tt01Serial([string]$AdbPath, [string]$Candidate) {
    if (-not $Candidate) { return $false }
    try {
        $state = (& $AdbPath -s $Candidate get-state 2>$null | Out-String).Trim()
        if ($LASTEXITCODE -ne 0 -or $state -ne "device") { return $false }
        $model = (& $AdbPath -s $Candidate shell getprop ro.product.model 2>$null | Out-String).Trim()
        return ($model -match "TT01")
    } catch { return $false }
}

function Connect-Zd1AdbCandidate([string]$AdbPath, [string]$Candidate) {
    if (-not $Candidate) { return $false }
    if (Test-Zd1Tt01Serial $AdbPath $Candidate) { return $true }
    if ($Candidate -match '^[^:\s]+:\d+$') {
        try { $null = & $AdbPath connect $Candidate 2>$null } catch { }
        Start-Sleep -Milliseconds 500
        if (Test-Zd1Tt01Serial $AdbPath $Candidate) { return $true }
        Start-Sleep -Milliseconds 1000
        return (Test-Zd1Tt01Serial $AdbPath $Candidate)
    }
    return $false
}

function Resolve-Zd1AdbSerial([string]$Requested, [string]$AdbPath) {
    if (-not $AdbPath -or -not (Test-Path $AdbPath)) {
        throw "adb が見つかりません: $AdbPath"
    }
    $requested = ([string]$Requested).Trim()
    if ($requested -and $requested -ne "auto") {
        if (Connect-Zd1AdbCandidate $AdbPath $requested) { return $requested }
    }
    # Prefer an already-connected TT01 (avoids a reconnect wait).
    try {
        $lines = & $AdbPath devices 2>$null
        foreach ($line in $lines) {
            if ($line -match '^(\S+)\s+device(\s|$)') {
                $candidate = $Matches[1]
                if (Test-Zd1Tt01Serial $AdbPath $candidate) { return $candidate }
            }
        }
    } catch { }
    $candidates = @(
        "100.118.165.22:5555",
        "node.tailcbb149.ts.net:5555",
        "192.168.0.250:5555"
    )
    foreach ($candidate in $candidates) {
        if ($candidate -eq $requested) { continue }
        if (Connect-Zd1AdbCandidate $AdbPath $candidate) { return $candidate }
    }
    if ($requested -and $requested -ne "auto") {
        throw "TT01にadb接続できません: $requested（Tailscale接続を確認してください）"
    }
    throw "TT01にadb接続できません。Tailscale接続とTT01のUSBデバッグを確認してください"
}

param(
    [string]$OutDir = (Join-Path $PSScriptRoot "zd1-ca"),
    [string]$DnsName = "node.tailcbb149.ts.net",
    [string[]]$IpAddresses = @("100.118.165.22", "192.168.0.250", "127.0.0.1"),
    [string]$P12Password = "",
    [switch]$NewCa
)

$ErrorActionPreference = "Stop"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$caPfx = Join-Path $OutDir "ca.pfx"
$caPwFile = Join-Path $OutDir "ca-password.txt"
$caCer = Join-Path $OutDir "zd1-ca.cer"
$caPem = Join-Path $OutDir "zd1-ca.pem"
$serverP12 = Join-Path $OutDir "server.p12"
$serverPwFile = Join-Path $OutDir "server-password.txt"
$serverCer = Join-Path $OutDir "server.cer"
$caSubject = "CN=ZD1 Local CA, O=ZD1"

function New-RandomPassword([int]$Length = 28) {
    $chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    $bytes = New-Object byte[] $Length
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    $sb = New-Object System.Text.StringBuilder
    foreach ($b in $bytes) { [void]$sb.Append($chars[$b % $chars.Length]) }
    return $sb.ToString()
}

function Write-Pem([System.Security.Cryptography.X509Certificates.X509Certificate2]$Cert, [string]$Path) {
    $b64 = [Convert]::ToBase64String($Cert.RawData, [Base64FormattingOptions]::InsertLineBreaks)
    $pem = "-----BEGIN CERTIFICATE-----`r`n$b64`r`n-----END CERTIFICATE-----`r`n"
    [System.IO.File]::WriteAllText($Path, $pem, (New-Object System.Text.ASCIIEncoding))
}

# --- CA ---------------------------------------------------------------
if ($NewCa -or -not (Test-Path $caPfx)) {
    $caPassword = New-RandomPassword
    Set-Content -Path $caPwFile -Value $caPassword -Encoding ASCII
    Write-Host "ローカルCAを作成します..."
    $ca = New-SelfSignedCertificate `
        -Subject $caSubject `
        -KeyAlgorithm RSA -KeyLength 4096 -HashAlgorithm SHA256 `
        -KeyExportPolicy Exportable `
        -KeyUsage CertSign, CRLSign, DigitalSignature `
        -CertStoreLocation "Cert:\CurrentUser\My" `
        -NotAfter (Get-Date).AddYears(10) `
        -TextExtension @("2.5.29.19={critical}{text}ca=1&pathlength=1")
    $secure = ConvertTo-SecureString -String $caPassword -Force -AsPlainText
    Export-PfxCertificate -Cert $ca -FilePath $caPfx -Password $secure | Out-Null
    Export-Certificate -Cert $ca -FilePath $caCer -Type CERT | Out-Null
    Write-Pem $ca $caPem
    Write-Host "CA: $caCer"
} else {
    $caPassword = (Get-Content $caPwFile -Raw).Trim()
    $secure = ConvertTo-SecureString -String $caPassword -Force -AsPlainText
    $caCert = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2(
        $caPfx, $caPassword,
        [System.Security.Cryptography.X509Certificates.X509KeyStorageFlags]::Exportable)
    $caThumb = $caCert.Thumbprint
    $ca = Get-ChildItem "Cert:\CurrentUser\My" |
        Where-Object { $_.Thumbprint -eq $caThumb -and $_.HasPrivateKey } |
        Select-Object -First 1
    if (-not $ca) {
        $imported = Import-PfxCertificate -FilePath $caPfx -CertStoreLocation "Cert:\CurrentUser\My" `
            -Password $secure -Exportable
        $ca = Get-Item "Cert:\CurrentUser\My\$($imported.Thumbprint)"
    }
    if (-not $ca) { throw "CAの秘密鍵を読み込めませんでした: $caPfx" }
    if (-not (Test-Path $caCer)) { Export-Certificate -Cert $ca -FilePath $caCer -Type CERT | Out-Null }
    if (-not (Test-Path $caPem)) { Write-Pem $ca $caPem }
    Write-Host "既存CAを使用します: $caCer"
}

# --- Server cert ------------------------------------------------------
$sanParts = @()
foreach ($ip in $IpAddresses) { $sanParts += "IPAddress=$ip" }
$sanParts += "DNS=$DnsName"
$sanParts += "DNS=localhost"
$san = "2.5.29.17={text}" + ($sanParts -join "&")
$eku = "2.5.29.37={text}1.3.6.1.5.5.7.3.1"

Write-Host "サーバー証明書を作成します: $DnsName"
$server = New-SelfSignedCertificate `
    -Subject "CN=$DnsName" `
    -Signer $ca `
    -KeyAlgorithm RSA -KeyLength 2048 -HashAlgorithm SHA256 `
    -KeyExportPolicy Exportable `
    -KeyUsage DigitalSignature, KeyEncipherment `
    -CertStoreLocation "Cert:\CurrentUser\My" `
    -NotAfter (Get-Date).AddDays(365) `
    -TextExtension @($san, $eku)

if (-not $P12Password) { $P12Password = New-RandomPassword }
Set-Content -Path $serverPwFile -Value $P12Password -Encoding ASCII

$p12secure = ConvertTo-SecureString -String $P12Password -Force -AsPlainText
Export-PfxCertificate -Cert $server -FilePath $serverP12 -Password $p12secure | Out-Null
Export-Certificate -Cert $server -FilePath $serverCer -Type CERT | Out-Null

# Remove the temporary server cert/key from the user store.
Remove-Item "Cert:\CurrentUser\My\$($server.Thumbprint)" -Force -ErrorAction SilentlyContinue

# --- Verify -----------------------------------------------------------
$chain = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2Collection
$chain.Import($serverP12, $P12Password, [System.Security.Cryptography.X509Certificates.X509KeyStorageFlags]::DefaultKeySet)
Write-Host ""
Write-Host "PKCS12: $serverP12"
Write-Host ("  エントリ数: " + $chain.Count)
foreach ($c in $chain) {
    $sanText = ($c.Extensions | Where-Object { $_.Oid.Value -eq "2.5.29.17" } | ForEach-Object { $_.Format($false) }) -join ", "
    Write-Host ("  - " + $c.Subject + " / SAN: " + $sanText)
}

$webuiCa = Join-Path (Split-Path -Parent $PSScriptRoot) "webui\zd1-ca.cer"
if (Test-Path (Split-Path -Parent $webuiCa)) {
    Copy-Item $caCer $webuiCa -Force
    Write-Host "CAをアプリ配布用にもコピー: $webuiCa"
}

Write-Host ""
Write-Host "CA証明書 (iPhoneにインストール): $caCer"
Write-Host "PKCS12パスワード: $P12Password"
Write-Host ""
Write-Host "次のコマンドでTT01へ配布できます:"
Write-Host ("  .\tools\enable-zd1-https.ps1 -Serial 192.168.0.250:5555 -Port 9443 -PublicUrl https://" + $DnsName + ":9443")
Write-Host ""
Write-Host "注意: TT01の8443はChromecastが使用中です。9443など空きポートを指定してください。"

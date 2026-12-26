# Run from the repository root on Windows with JDK 17 and Android SDK Build Tools 36.
$ErrorActionPreference = 'Stop'
$toolsDir = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0'
$signDir = Join-Path $PWD '.local\signing'
$store = Join-Path $signDir 'CodecTweaker.p12'
$secret = Join-Path $signDir 'password.dpapi'
$inputApk = 'app\app\build\outputs\apk\release\app-release-unsigned.apk'
if (!(Test-Path -LiteralPath $inputApk)) { throw 'Run :app:assembleRelease first' }
New-Item -ItemType Directory -Force $signDir | Out-Null
if (!(Test-Path -LiteralPath $secret)) {
    if (Test-Path -LiteralPath $store) { throw 'Missing password for the existing signing key' }
    $bytes = New-Object byte[] 32
    [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $password = ConvertTo-SecureString -String ([Convert]::ToBase64String($bytes)) -AsPlainText -Force
    ConvertFrom-SecureString $password | Set-Content -LiteralPath $secret
    $newKey = $true
} else {
    $password = Get-Content -LiteralPath $secret | ConvertTo-SecureString
    if (!(Test-Path -LiteralPath $store)) { throw 'Restore the original signing key before signing an update' }
}
try {
    $env:CODECTWEAKER_SIGN_PASS = [Net.NetworkCredential]::new('', $password).Password
    if ($newKey) {
        & "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -keystore $store -storetype PKCS12 -alias codectweaker -storepass:env CODECTWEAKER_SIGN_PASS -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=CodecTweaker Release'
        if ($LASTEXITCODE) { throw 'Key generation failed' }
    }
    $metadata = Get-Content -Raw (Join-Path (Split-Path $inputApk) 'output-metadata.json') | ConvertFrom-Json
    $apk = 'dist\CodecTweaker-' + $metadata.elements[0].versionName + '.apk'
    & "$toolsDir\zipalign.exe" -c -P 16 4 $inputApk
    if ($LASTEXITCODE) { throw 'APK alignment failed' }
    & "$toolsDir\apksigner.bat" sign --ks $store --ks-key-alias codectweaker --ks-pass env:CODECTWEAKER_SIGN_PASS --v4-signing-enabled false --out $apk $inputApk
    if ($LASTEXITCODE) { throw 'Signing failed' }
    & "$toolsDir\apksigner.bat" verify --verbose --print-certs $apk
    if ($LASTEXITCODE) { throw 'Signature verification failed' }
    $hash = (Get-FileHash $apk -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $(Split-Path $apk -Leaf)" | Set-Content -Encoding ascii "$apk.sha256"
    Write-Output "$apk SHA-256 $hash"
} finally {
    Remove-Item Env:CODECTWEAKER_SIGN_PASS -ErrorAction SilentlyContinue
}

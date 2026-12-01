$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

$keystorePath = "C:\Users\Malcerz\Documents\Malcerz_android_rsa.p12"
if (-not (Test-Path $keystorePath)) {
    Write-Error "Nie znaleziono pliku klucza: $keystorePath"
    exit 1
}

if (Test-Path "C:\Program Files\Android\Android Studio\jbr") {
    $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
}

Write-Host "==================================================" -ForegroundColor Cyan
Write-Host "  Reverb-TTS Release Builder (PKCS12 Signing)     " -ForegroundColor Cyan
Write-Host "==================================================" -ForegroundColor Cyan
Write-Host "Klucz: $keystorePath" -ForegroundColor DarkGray
Write-Host ""

$secPass = Read-Host "Podaj hasło do klucza Malcerz_android_rsa.p12" -AsSecureString
$bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secPass)
try {
    $plainPass = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    $env:KEYSTORE_PATH = $keystorePath
    $env:KEYSTORE_PASSWORD = $plainPass
    $env:KEY_PASSWORD = $plainPass

    Write-Host "`nKompilowanie i podpisywanie wersji Release..." -ForegroundColor Green
    & .\gradlew.bat assembleRelease
    if ($LASTEXITCODE -ne 0) {
        throw "Budowanie assembleRelease zakończyło się błędem (kod $LASTEXITCODE)."
    }
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    Remove-Item Env:\KEYSTORE_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:\KEY_PASSWORD -ErrorAction SilentlyContinue
}

$outApk = Join-Path $PSScriptRoot "app\build\outputs\apk\release\app-release.apk"
$rootCopy = Join-Path $PSScriptRoot "app-release.apk"
if (Test-Path $outApk) {
    Copy-Item $outApk $rootCopy -Force
    Write-Host "`nGOTOWE! Podpisany plik APK Release:" -ForegroundColor Green
    Write-Host "  -> $rootCopy" -ForegroundColor Yellow
    Write-Host "  -> $outApk" -ForegroundColor DarkGray
}

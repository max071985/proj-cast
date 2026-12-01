[CmdletBinding()]
param(
    [string]$UsbDrive,
    [string]$AdbIp,
    [string]$OtaIp,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$apkPath = Join-Path $repoRoot "tv-receiver\build\outputs\apk\debug\tv-receiver-debug.apk"
$adbExe = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"

if (-not $SkipBuild) {
    Write-Host "Building :tv-receiver:assembleDebug..." -ForegroundColor Cyan
    Push-Location $repoRoot
    try {
        & ".\gradlew.bat" ":tv-receiver:assembleDebug"
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }
}

if (-not (Test-Path $apkPath)) {
    throw "APK not found at $apkPath. Run without -SkipBuild first."
}

if ($OtaIp) {
    $otaUrl = "http://${OtaIp}:8080/update"
    Write-Host "Pushing APK over LAN OTA to $otaUrl..." -ForegroundColor Cyan
    $resp = & curl.exe --fail-with-body -sS --max-time 30 -X POST -H "Expect:" -H "Content-Type: application/vnd.android.package-archive" --data-binary "@$apkPath" $otaUrl
    if ($LASTEXITCODE -ne 0) {
        throw "OTA upload failed with exit code ${LASTEXITCODE}: $resp"
    }
    Write-Host "OTA Response: $resp" -ForegroundColor Green
    Write-Host "Confirm 'Install / Update' on the projector remote if prompted." -ForegroundColor Yellow
}

if ($UsbDrive) {
    $driveClean = $UsbDrive.TrimEnd('\', ':')
    $destDir = "${driveClean}:\"
    if (-not (Test-Path $destDir)) {
        throw "USB drive '$destDir' not found."
    }
    $destApk = Join-Path $destDir "ProjCast-Phase0-Diag.apk"
    Copy-Item -Path $apkPath -Destination $destApk -Force
    Write-Host "Copied APK to USB drive: $destApk" -ForegroundColor Green
    Write-Host "Plug the USB drive into the Thundeal projector and install via File Manager." -ForegroundColor Yellow
}

if ($AdbIp) {
    if (-not (Test-Path $adbExe)) {
        throw "adb.exe not found at $adbExe"
    }
    $target = if ($AdbIp -match ":\d+$") { $AdbIp } else { "${AdbIp}:5555" }
    Write-Host "Connecting to $target via ADB..." -ForegroundColor Cyan
    & $adbExe connect $target
    if ($LASTEXITCODE -ne 0) {
        throw "adb connect failed for $target"
    }
    Write-Host "Installing APK on $target..." -ForegroundColor Cyan
    & $adbExe -s $target install -r $apkPath
    if ($LASTEXITCODE -ne 0) {
        throw "adb install failed"
    }
    Write-Host "Launching ProjCast..." -ForegroundColor Cyan
    & $adbExe -s $target shell am start -n "com.projcast.tv/.ui.MainActivity"
}

if (-not $UsbDrive -and -not $AdbIp -and -not $OtaIp) {
    Write-Host "Debug APK ready: $apkPath" -ForegroundColor Green
    Write-Host "Usage:" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -OtaIp 10.0.0.42" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -UsbDrive E:" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -AdbIp 10.0.0.42" -ForegroundColor Gray
}

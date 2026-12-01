[CmdletBinding()]
param(
    [string]$UsbDrive,
    [string]$AdbIp,
    [string]$OtaIp,
    [switch]$AutoAdb,
    [switch]$AutoOta,
    [switch]$Release,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"


$repoRoot = Split-Path -Parent $PSScriptRoot
$gradleTask = if ($Release) { ":tv-receiver:assembleRelease" } else { ":tv-receiver:assembleDebug" }
$apkRelPath = if ($Release) {
    "tv-receiver\build\outputs\apk\release\tv-receiver-release.apk"
} else {
    "tv-receiver\build\outputs\apk\debug\tv-receiver-debug.apk"
}
$apkPath = Join-Path $repoRoot $apkRelPath
$adbExe = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"

if ($AutoAdb -and -not $AdbIp) {
    throw "Specify -AdbIp <ip>."
}

if ($AutoOta -and -not $OtaIp) {
    throw "Specify -OtaIp <ip>."
}

if (-not $SkipBuild) {
    Write-Host "Building $gradleTask..." -ForegroundColor Cyan
    Push-Location $repoRoot
    try {
        & ".\gradlew.bat" $gradleTask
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
    $destApk = Join-Path $destDir "ProjCast.apk"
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
    Write-Host "APK ready: $apkPath" -ForegroundColor Green
    Write-Host "Usage:" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -AdbIp <ip>" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -OtaIp <ip>" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -AdbIp <ip> -Release" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -UsbDrive E:" -ForegroundColor Gray
}

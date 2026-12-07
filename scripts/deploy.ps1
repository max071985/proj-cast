[CmdletBinding()]
param(
    [string]$UsbDrive,
    [string]$AdbIp,
    [string]$OtaIp,
    [string]$OtaToken = $env:PROJCAST_OTA_TOKEN,
    [string]$CertPin = $env:PROJCAST_CERT_PIN,
    [string]$ProjectorUuid = $env:PROJCAST_DEVICE_UUID,
    [switch]$AutoAdb,
    [switch]$AutoOta,
    [switch]$DebugBuild,
    [switch]$AllowUnpinnedOta,
    [switch]$AllowUnpinnedAdb,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"

function Read-LocalProperties {
    param([string]$RepoRoot)
    $props = @{}
    $propsPath = Join-Path $RepoRoot "local.properties"
    if (-not (Test-Path $propsPath)) {
        return $props
    }
    foreach ($line in Get-Content -Path $propsPath) {
        $trimmed = $line.Trim()
        if (-not $trimmed -or $trimmed.StartsWith("#") -or $trimmed.StartsWith("!")) {
            continue
        }
        $idx = $trimmed.IndexOf('=')
        if ($idx -le 0) { continue }
        $key = $trimmed.Substring(0, $idx).Trim()
        $val = $trimmed.Substring($idx + 1).Trim()
        $val = $val.Replace('\\', '\').Replace('\:', ':')
        $props[$key] = $val
    }
    return $props
}

function Get-JavaMajorVersion {
    param([string]$JavaHomePath)
    if (-not $JavaHomePath) { return 0 }
    $javaExe = Join-Path $JavaHomePath "bin\java.exe"
    if (-not (Test-Path $javaExe)) { return 0 }
    try {
        $out = & cmd /c "`"$javaExe`" -version 2>&1"
        $joined = ($out | Out-String)
        if ($joined -match 'version "(\d+)') {
            return [int]$Matches[1]
        }
    } catch {
        return 0
    }
    return 0
}

function Resolve-GradleJavaHome {
    param([hashtable]$LocalProps)

    $candidates = @()
    if ($LocalProps.ContainsKey("java.home")) { $candidates += $LocalProps["java.home"] }
    if ($env:PROJCAST_JAVA_HOME) { $candidates += $env:PROJCAST_JAVA_HOME }
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }

    foreach ($cand in $candidates) {
        $ver = Get-JavaMajorVersion -JavaHomePath $cand
        if ($ver -ge 17 -and $ver -le 23) {
            return $cand
        }
    }

    $jdksDir = Join-Path $env:USERPROFILE ".jdks"
    if (Test-Path $jdksDir) {
        $dirs = Get-ChildItem -Path $jdksDir -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending
        foreach ($d in $dirs) {
            $ver = Get-JavaMajorVersion -JavaHomePath $d.FullName
            if ($ver -ge 17 -and $ver -le 23) {
                return $d.FullName
            }
        }
    }
    return $null
}

function Resolve-AdbExecutable {
    param([hashtable]$LocalProps)

    $sdkDirs = @()
    if ($LocalProps.ContainsKey("sdk.dir")) { $sdkDirs += $LocalProps["sdk.dir"] }
    if ($env:ANDROID_HOME) { $sdkDirs += $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { $sdkDirs += $env:ANDROID_SDK_ROOT }
    if ($env:LOCALAPPDATA) { $sdkDirs += (Join-Path $env:LOCALAPPDATA "Android\Sdk") }

    foreach ($sdk in $sdkDirs) {
        if (-not $sdk) { continue }
        $candidate = Join-Path $sdk "platform-tools\adb.exe"
        if (Test-Path $candidate) {
            return $candidate
        }
    }

    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}

function Resolve-ProjectorIpBySsdp {
    param(
        [string]$ExpectedUuid,
        [string]$SpkiPin
    )

    $msearch = @(
        "M-SEARCH * HTTP/1.1",
        "HOST: 239.255.255.250:1900",
        "MAN: `"ssdp:discover`"",
        "MX: 2",
        "ST: urn:dial-multiscreen-org:service:dial:1",
        "",
        ""
    ) -join "`r`n"
    $payload = [System.Text.Encoding]::UTF8.GetBytes($msearch)

    $udp = New-Object System.Net.Sockets.UdpClient
    try {
        $udp.Client.ReceiveTimeout = 600
        $multicastEndpoint = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Parse("239.255.255.250"), 1900)
        [void]$udp.Send($payload, $payload.Length, $multicastEndpoint)

        $deadline = (Get-Date).AddMilliseconds(2500)
        $seenIps = New-Object System.Collections.Generic.HashSet[string]
        while ((Get-Date) -lt $deadline) {
            try {
                $remote = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0)
                $bytes = $udp.Receive([ref]$remote)
                $text = [System.Text.Encoding]::UTF8.GetString($bytes)

                $location = $null
                $server = $null
                foreach ($line in ($text -split "`r`n|`n")) {
                    $idx = $line.IndexOf(':')
                    if ($idx -le 0) { continue }
                    $name = $line.Substring(0, $idx).Trim()
                    $val = $line.Substring($idx + 1).Trim()
                    if ($name -ieq "LOCATION") { $location = $val }
                    elseif ($name -ieq "SERVER") { $server = $val }
                }

                if ($location -match '^https?://(\d{1,3}(?:\.\d{1,3}){3})(?::(\d+))?/') {
                    $ip = $Matches[1]
                    $port = if ($Matches[2]) { [int]$Matches[2] } else { 80 }
                    if (($server -like "*ProjCast*") -or ($port -eq 8080)) {
                        if ($seenIps.Add($ip)) {
                            try {
                                $curlArgs = @("-sS", "--proto", "=https", "--max-time", "2", "-k")
                                if ($SpkiPin) {
                                    $curlArgs += @("--pinnedpubkey", $SpkiPin)
                                }
                                $curlArgs += "https://${ip}:8443/api/health"
                                $healthRaw = & curl.exe @curlArgs 2>$null
                                if ($LASTEXITCODE -eq 0 -and $healthRaw) {
                                    $health = $healthRaw | ConvertFrom-Json
                                    if ($health.service -eq "projcast") {
                                        if (-not $ExpectedUuid -or $health.deviceUuid -eq $ExpectedUuid) {
                                            return $ip
                                        }
                                    }
                                }
                            } catch {
                                # Ignore non-matching or unreachable candidates
                            }
                        }
                    }
                }
            } catch [System.Net.Sockets.SocketException] {
                # Timeout on individual receive; continue until deadline
            }
        }
    } finally {
        $udp.Close()
    }
    return $null
}

$repoRoot = Split-Path -Parent $PSScriptRoot
$localProps = Read-LocalProperties -RepoRoot $repoRoot
$localCfgPath = Join-Path $PSScriptRoot "deploy.local.psd1"
if (Test-Path $localCfgPath) {
    $localCfg = Import-PowerShellDataFile -Path $localCfgPath
    if (-not $OtaToken -and $localCfg.ContainsKey("OtaToken")) {
        $OtaToken = [string]$localCfg["OtaToken"]
    }
    if (-not $CertPin -and $localCfg.ContainsKey("CertPin")) {
        $CertPin = [string]$localCfg["CertPin"]
    }
}

$gradleTask = if ($DebugBuild) { ":tv-receiver:assembleDebug" } else { ":tv-receiver:assembleRelease" }
$apkRelPath = if ($DebugBuild) {
    "tv-receiver\build\outputs\apk\debug\tv-receiver-debug.apk"
} else {
    "tv-receiver\build\outputs\apk\release\tv-receiver-release.apk"
}
$apkPath = Join-Path $repoRoot $apkRelPath

if ($CertPin -and $CertPin -notmatch '^sha256//[A-Za-z0-9+/=]{43,44}$') {
    throw "Invalid -CertPin format. Expected 'sha256//<base64-sha256>'."
}

if ($DebugBuild) {
    Write-Warning "Building DEBUG APK (android:debuggable=true). Use release builds for production deployment."
}

if ($AutoOta -or $OtaIp) {
    if (-not $OtaToken) {
        throw "One-time OTA code is required. Press 'Allow Updates' on the projector remote and pass -OtaToken <code-from-screen> or set `$env:PROJCAST_OTA_TOKEN."
    }
    if ($OtaToken -notmatch '^[A-Za-z0-9-]{8,64}$') {
        throw "Invalid -OtaToken format."
    }
    if (-not $CertPin -and -not $AllowUnpinnedOta) {
        throw "TLS SPKI pin (-CertPin 'sha256//...') is required for OTA upload. Read 'SPKI Pin' on the projector's armed OTA screen, or pass -AllowUnpinnedOta explicitly."
    }
}

if ($AutoAdb -and -not $AdbIp) {
    if (-not $CertPin -and -not $AllowUnpinnedAdb) {
        throw "TLS SPKI pin (-CertPin 'sha256//...') is required for -AutoAdb discovery. Pass -CertPin, -AdbIp <ip>, or -AllowUnpinnedAdb explicitly."
    }
    if (-not $CertPin) {
        Write-Warning "Discovering ADB target via SSDP without TLS certificate pinning (-AllowUnpinnedAdb)."
    }
    $AdbIp = Resolve-ProjectorIpBySsdp -ExpectedUuid $ProjectorUuid -SpkiPin $CertPin
    if (-not $AdbIp) {
        throw "Could not discover ProjCast projector via SSDP on the local network."
    }
    Write-Host "Discovered projector IP via SSDP: $AdbIp" -ForegroundColor Green
}

if ($AutoOta -and -not $OtaIp) {
    if (-not $CertPin) {
        Write-Warning "Discovering OTA target via SSDP without TLS certificate pinning (-AllowUnpinnedOta)."
    }
    $OtaIp = Resolve-ProjectorIpBySsdp -ExpectedUuid $ProjectorUuid -SpkiPin $CertPin
    if (-not $OtaIp) {
        throw "Could not discover ProjCast projector via SSDP on the local network."
    }
    Write-Host "Discovered projector IP via SSDP: $OtaIp" -ForegroundColor Green
}

if (-not $SkipBuild) {
    Write-Host "Building $gradleTask..." -ForegroundColor Cyan
    Push-Location $repoRoot
    try {
        $resolvedJava = Resolve-GradleJavaHome -LocalProps $localProps
        if ($resolvedJava) {
            $env:JAVA_HOME = $resolvedJava
        }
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
    $otaUrl = "https://${OtaIp}:8443/update"
    $apkSha256 = (Get-FileHash -Algorithm SHA256 -Path $apkPath).Hash.ToLowerInvariant()
    Write-Host "Pushing APK (sha256=$apkSha256) over pinned HTTPS OTA to $otaUrl..." -ForegroundColor Cyan

    $curlConfig = @(
        "header = `"X-ProjCast-OTA-Token: $OtaToken`"",
        "header = `"X-ProjCast-OTA-SHA256: $apkSha256`"",
        "header = `"Expect:`"",
        "header = `"Content-Type: application/vnd.android.package-archive`""
    ) -join "`n"

    $curlArgs = @("--fail-with-body", "-sS", "--proto", "=https", "--max-time", "30", "-k")
    if ($CertPin) {
        $curlArgs += @("--pinnedpubkey", $CertPin)
    } else {
        Write-Warning "Uploading OTA without TLS certificate pinning (-AllowUnpinnedOta)."
    }
    $curlArgs += @("-X", "POST", "--config", "-", "--data-binary", "@$apkPath", $otaUrl)

    $resp = $curlConfig | & curl.exe @curlArgs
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
    $adbExe = Resolve-AdbExecutable -LocalProps $localProps
    if (-not $adbExe) {
        throw "adb.exe not found. Set sdk.dir in local.properties or ANDROID_HOME."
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
    Write-Host "  .\scripts\deploy.ps1 -AutoAdb" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -AutoOta -OtaToken <code-from-tv> -CertPin 'sha256//...'" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -AutoAdb -DebugBuild" -ForegroundColor Gray
    Write-Host "  .\scripts\deploy.ps1 -UsbDrive E:" -ForegroundColor Gray
}

# ProjCast

Hardware-accelerated Android TV Cast receiver (`tv-receiver`) and Android Phone remote companion (`phone-companion`) for casting Twitch streams, YouTube videos, and direct HLS/MP4 URLs over your local network.

## Modules

- **`tv-receiver` (`com.projcast.tv`)** — Android TV / projector receiver running an ExoPlayer/Media3 playback engine, SSDP/DIAL YouTube Cast listener (`:1900` UDP, `:8080` HTTP), and a TLS-secured Web Remote / control API (`:8443` HTTPS/WSS).
- **`phone-companion` (`com.projcast.phone`)** — Jetpack Compose Android companion app with LAN SSDP discovery, Share Sheet (`ACTION_SEND`) support, volume-key control, favorites, and stream quality/config controls.

## Using ProjCast

1. **Install the apps** from the latest GitHub Release:
   - Install `tv-receiver-release.apk` on your Android TV / projector.
   - Install `phone-companion-release.apk` on your Android phone.
2. **Pair your phone or browser:**
   - Open ProjCast on the TV/projector to view the standby screen with the 8-character pairing code (`XXXX-XXXX`) and QR code.
   - On the phone app, wait for LAN auto-discovery (or enter the projector IP in **Settings**), then enter the 8-character pairing code.
   - Alternatively, scan the QR code or open the displayed `https://<ip>:8443` URL in a browser to use the built-in Web Remote.
3. **Cast media:**
   - Paste a Twitch channel/URL, YouTube URL, or direct HLS/MP4 URL into the phone app or Web Remote, use Android's **Share** sheet to send links directly to ProjCast, or cast from the YouTube app via DIAL when enabled.
4. **Updating:**
   - **TV / Projector:** Select **Check Update** on the TV standby screen.
   - **Phone:** Open **Settings** (gear icon) and tap **Check for Updates**.

To deliver automatic shutdown requests through an always-on ADB host, see the
[ProjCast power delivery host setup](docs/projector-power-host.md).

## Local Build & Test

Requires **JDK 17–21** (e.g., Temurin 21) and Android SDK 36 (`compileSdk = 36`, `minSdk = 28`, `targetSdk = 35`):

```bash
./gradlew testDebugUnitTest assembleDebug lintDebug --console=plain
```

### Local Release Builds & Deployment

To build signed release APKs locally, provide signing credentials via `keystore.properties` (or `PROJCAST_KEYSTORE_PATH`, `PROJCAST_KEYSTORE_PASSWORD`, `PROJCAST_KEY_ALIAS`, `PROJCAST_KEY_PASSWORD`) and run:

```bash
./gradlew :tv-receiver:assembleRelease :phone-companion:assembleRelease --console=plain
```

You can deploy `tv-receiver` locally via `scripts/deploy.ps1` (ADB, pinned HTTPS OTA, or USB):

```powershell
.\scripts\deploy.ps1 -AutoAdb -CertPin 'sha256//...'
.\scripts\deploy.ps1 -AutoOta -OtaToken <code-from-tv> -CertPin 'sha256//...'
.\scripts\deploy.ps1 -UsbDrive E:
```

## Security

See [SECURITY.md](SECURITY.md) for details on TLS/SPKI pinning, pairing cryptography, at-rest secret storage, SSRF protections, and update verification.

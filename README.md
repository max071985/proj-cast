# ProjCast

Hardware-accelerated Android TV Cast receiver (`tv-receiver`) and Android Phone remote companion (`phone-companion`) for casting Twitch streams, YouTube videos, and direct HLS/MP4 URLs.

## Modules

- **`tv-receiver` (`com.projcast.tv`)** — Android TV receiver running an ExoPlayer/Media3 playback engine, SSDP/DIAL YouTube Cast listener (`:1900` UDP, `:8080` HTTP), and a TLS-secured Web Remote / control API (`:8443` HTTPS/WSS).
- **`phone-companion` (`com.projcast.phone`)** — Jetpack Compose Android companion app with LAN SSDP discovery, Share Sheet (`ACTION_SEND`) support, volume-key control, and SPKI-pinned HTTPS/WSS transport.

## Security Architecture

- **Self-Signed TLS + SPKI Pinning:** `tv-receiver` generates an ECDSA `secp256r1` keypair and 365-day X.509 certificate in PKCS#12 protected by `AndroidKeyStore`. `phone-companion` and `scripts/deploy.ps1` pin the server's SPKI SHA-256 fingerprint (`sha256//...`).
- **Certificate-Bound Pairing:** Pairing uses an 8-character code (`XXXX-XXXX`, 10-minute TTL, gated to the visible standby screen) with a single-use challenge nonce and `PBKDF2WithHmacSHA256` (100,000 iterations) + `HmacSHA256` proof bound to the server's SPKI hash.
- **At-Rest Secret Encryption:** Session token SHA-256 hashes, TLS keystore passwords, and companion credentials are encrypted with `AndroidKeyStore` AES-256-GCM (`SecretStore`).
- **SSRF & Update Verification:** Media playback enforces HTTPS, `followSslRedirects(false)`, DNS/IP-literal/network-socket filtering (`MediaNetworkGuard`), and OTA/GitHub updates verify package name, non-downgrade `versionCode`, SHA-256 digests, and matching signing certificates (`OtaUpdater`, `GitHubReleaseUpdater`).

## Local Build & Test

Requires **JDK 17–21** (e.g., Temurin 21) and Android SDK 36 (`compileSdk = 36`, `minSdk = 28`, `targetSdk = 35`):

```bash
./gradlew testDebugUnitTest assembleDebug lintDebug --console=plain
```

## Release Signing & GitHub Actions Releases

1. **Generate a release signing keystore once** (keep it outside the repository):
   ```bash
   keytool -genkeypair -v -keystore projcast-release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias projcast
   ```
2. **Configure GitHub Actions repository secrets** (*Settings → Secrets and variables → Actions*):
   - `PROJCAST_KEYSTORE_BASE64`: Base64-encoded contents of `projcast-release.jks`
   - `PROJCAST_KEYSTORE_PASSWORD`: Keystore password
   - `PROJCAST_KEY_ALIAS`: Key alias (e.g., `projcast`)
   - `PROJCAST_KEY_PASSWORD`: Key password
3. **Publish a release:** Bump `versionCode` and `versionName` in `tv-receiver/build.gradle.kts` (and `phone-companion/build.gradle.kts` if updating the companion), commit, tag, and push:
   ```bash
   git tag v0.6.0
   git push origin main --tags
   ```
   The [Release workflow](.github/workflows/release.yml) builds, signs, hashes (`SHA256SUMS.txt`), and attaches `tv-receiver-release.apk` and `phone-companion-release.apk` to the GitHub Release, which the projector's **Check Update** button fetches automatically.

# ProjCast Security Architecture

- **Self-Signed TLS + SPKI Pinning:** `tv-receiver` generates an ECDSA `secp256r1` keypair and 365-day X.509 certificate in PKCS#12 protected by `AndroidKeyStore`. `phone-companion` and `scripts/deploy.ps1` pin the server's SPKI SHA-256 fingerprint (`sha256//...`).
- **Certificate-Bound Pairing:** Pairing uses an 8-character code (`XXXX-XXXX`, 10-minute TTL, gated to the visible standby screen) with a single-use challenge nonce and `PBKDF2WithHmacSHA256` (100,000 iterations) + `HmacSHA256` proof bound to the server's SPKI hash.
- **At-Rest Secret Encryption:** Session token SHA-256 hashes, TLS keystore passwords, and companion credentials are encrypted with `AndroidKeyStore` AES-256-GCM (`SecretStore`).
- **SSRF & Network Guard:** Media playback enforces HTTPS, `followSslRedirects(false)`, and DNS/IP-literal/network-socket filtering (`MediaNetworkGuard`).
- **Update Verification:** Local OTA (`OtaUpdater`) and GitHub Releases updaters (`GitHubReleaseUpdater` on TV, `PhoneReleaseUpdater` on phone) pin allowed GitHub release hosts over HTTPS, verify SHA-256 digests (`SHA256SUMS.txt` / release asset digest), and check package name, non-downgrade `versionCode`, and matching APK signing certificates before triggering installation.

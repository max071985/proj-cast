# ProjCast power delivery host

Run the helper on an always-on host with Python 3.8 or later, curl with
`--pinnedpubkey` support, and current Android platform-tools. The receiver must
be running ProjCast and have authorized this host for network ADB. Restrict ADB
access to the trusted host or network and keep the paired token private.

## Set up the host

1. On the receiver, open the ProjCast standby pairing screen. Read the receiver
   IP and the full `fp` value from the on-screen pairing QR. The fingerprint is
   the 64-character SHA-256 hash of the receiver's TLS public key. Keep it from
   this trusted source, including when reconfiguring the host.
2. Find the receiver's ADB **connection port** in its debugging settings. Connect
   and authorize the host through the receiver's normal debugging workflow. From
   the same host, identify the physical receiver and read its hardware serial:

   ```text
   adb devices -l
   adb -s RECEIVER_IP:ADB_PORT shell getprop ro.serialno
   ```

   Check the result against the intended receiver during setup. The helper
   requires a nonempty hardware serial. Update the helper's port when Android
   Wireless Debugging rotates its connection port.
3. Create a dedicated paired session for the host. Keep the standby screen open
   and enter the displayed code at the prompt. The command writes its token to
   stdout, so capture stdout directly into your service's secret store or your
   shell environment. For example, with PowerShell:

   ```powershell
   $env:PROJCAST_POWER_TOKEN = python scripts/projector-power.py --receiver RECEIVER_IP --spki SPKI_HEX pair
   ```

4. Run the helper under the account that owns the authorized ADB keys. Configure
   your service manager to supply `PROJCAST_POWER_TOKEN` and restart the helper
   after a host reboot:

   ```text
   python scripts/projector-power.py --receiver RECEIVER_IP --spki SPKI_HEX run --adb-port ADB_PORT --adb-serial HARDWARE_SERIAL
   ```

   The helper accepts `--https-port` before `run` if ProjCast uses a port other
   than 8443. Use `--adb` after `run` if ADB is outside the service's PATH.

## Shutdown behavior

Enable auto-off on the projector or a paired remote. After a video that played
reaches its end, ProjCast starts a 60-second countdown if the helper has polled
in the last 15 seconds. Select **Cancel turning off** or start another cast to
keep the projector on. Pausing, manually stopping, buffering, and playback
errors do not start a countdown.

The helper calls `POST /api/power/claim` every two seconds while the configured
ADB device is reachable and its serial matches. HTTPS checks the configured
ProjCast public-key pin before sending the paired bearer token. The receiver
expires unclaimed requests after 15 seconds and clears them when the request is
claimed or playback cancels it. ProjCast uses its regular paired session
authorization for this route. Run one helper per receiver and use the receiver's
paired-session controls to revoke the token if the host is retired.

An explicit `{"off":true}` response authorizes one attempt at
`svc power shutdown`. The same ADB shell checks the hardware serial again
before executing the command. A lost claim response or failed shutdown attempt
requires a new request. Once a claim succeeds, playback cancellation can only
affect subsequent requests.

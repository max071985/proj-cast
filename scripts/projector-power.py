#!/usr/bin/env python3
"""Deliver one-shot ProjCast shutdown requests through an authorized ADB host."""

import argparse
import base64
import getpass
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import subprocess
import sys
import time


def run(command, timeout=4, input_text=None):
    environment = os.environ.copy()
    environment.pop("PROJCAST_POWER_TOKEN", None)
    result = subprocess.run(
        command, input=input_text, capture_output=True, text=True,
        timeout=timeout, env=environment,
    )
    if result.returncode:
        raise RuntimeError(f"{command[0]} failed (exit {result.returncode})")
    return result.stdout.strip()


def request(args, path, *, body=None, token=None, post=False):
    pin = base64.b64encode(bytes.fromhex(args.spki)).decode("ascii")
    command = [
        args.curl, "-q", "--noproxy", "*", "--proto", "=https",
        "--insecure", "--pinnedpubkey", f"sha256//{pin}", "--max-time", "3",
        "--silent", "--show-error", "--write-out", "\n%{http_code}",
    ]
    config = ""
    if token is not None:
        config += f'header = "Authorization: Bearer {token}"\n'
    if body is not None:
        payload = json.dumps(json.dumps(body, separators=(",", ":")))
        config += f'header = "Content-Type: application/json"\ndata = {payload}\n'
    if post:
        command += ["--request", "POST"]
    command += ["--config", "-", f"https://{args.receiver}:{args.https_port}{path}"]
    payload, _, status = run(command, input_text=config).rpartition("\n")
    if status != "200":
        raise RuntimeError(f"Receiver returned HTTP {status}")
    result = json.loads(payload)
    if not isinstance(result, dict):
        raise RuntimeError("Expected a JSON object from receiver")
    return result


def pair(args):
    code = getpass.getpass("ProjCast standby pairing code: ").strip().replace("-", "").upper()
    if not re.fullmatch(r"[A-Z0-9]{8}", code):
        raise RuntimeError("Expected an eight-character ProjCast pairing code")
    challenge = request(args, "/api/pair/challenge")
    nonce = challenge.get("nonce", "")
    if (challenge.get("certFingerprint") != args.spki
            or not isinstance(nonce, str) or not re.fullmatch(r"[0-9a-f]+", nonce)):
        raise RuntimeError("Unexpected pairing challenge")
    client_nonce = secrets.token_hex(16)
    salt = f"projcast-pair-salt-v1:{args.spki}".encode()
    key = hashlib.pbkdf2_hmac("sha256", code.encode(), salt, 100_000)
    message = f"projcast-pair-v1:{args.spki}:{nonce}:{client_nonce}".encode()
    proof = hmac.digest(key, message, "sha256").hex()
    response = request(args, "/api/pair", post=True, body={
        "nonce": nonce, "clientNonce": client_nonce, "proof": proof,
    })
    print(validate_token(response.get("token")))


def validate_token(token):
    if not isinstance(token, str) or not re.fullmatch(r"[0-9a-f]{64}", token):
        raise RuntimeError("Expected a ProjCast paired session token")
    return token


def find_transport(args):
    endpoint = f"{args.receiver}:{args.adb_port}"
    for line in run([args.adb, "devices", "-l"]).splitlines()[1:]:
        fields = line.split()
        if fields[:2] == [endpoint, "device"]:
            for field in fields[2:]:
                if re.fullmatch(r"transport_id:[1-9][0-9]*", field):
                    return [args.adb, "-t", field.split(":")[1]]
    run([args.adb, "connect", endpoint])
    raise RuntimeError("Waiting for the authorized ADB transport")


def poll(args, token):
    adb = find_transport(args)
    serial = run([*adb, "shell", "-T", "getprop", "ro.serialno"])
    if serial != args.adb_serial:
        raise RuntimeError("ADB hardware serial mismatch")

    started = time.time()
    claim = request(args, "/api/power/claim", token=token, post=True)
    if type(claim.get("off")) is not bool:
        raise RuntimeError("Expected a boolean off claim")
    if not claim["off"]:
        return
    if not 0 <= time.time() - started <= 4:
        raise RuntimeError("Discarded delayed shutdown claim")

    # Check again in the same shell that can run shutdown. The serial is validated by argparse.
    command = f'[ "$(getprop ro.serialno)" = "{args.adb_serial}" ] && svc power shutdown'
    print("Claimed shutdown request. Attempting shutdown once.", file=sys.stderr)
    run([*adb, "shell", "-T", command])


def port(value):
    number = int(value)
    if not 1 <= number <= 65535:
        raise argparse.ArgumentTypeError("Expected a port between 1 and 65535")
    return number


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--receiver", required=True, type=ipaddress.IPv4Address)
    parser.add_argument("--spki", required=True, help="trusted receiver SHA-256 SPKI hex")
    parser.add_argument("--https-port", type=port, default=8443)
    parser.add_argument("--curl", default="curl")
    modes = parser.add_subparsers(dest="mode", required=True)
    modes.add_parser("pair", help="print a dedicated paired session token")
    host = modes.add_parser("run", help="poll and deliver requests")
    host.add_argument("--adb", default="adb")
    host.add_argument("--adb-port", type=port, required=True)
    host.add_argument("--adb-serial", required=True, help="trusted ro.serialno value")
    args = parser.parse_args()
    args.spki = args.spki.lower()
    if not re.fullmatch(r"[0-9a-f]{64}", args.spki):
        parser.error("--spki must contain 64 hexadecimal characters")
    if args.mode == "pair":
        pair(args)
        return
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,128}", args.adb_serial):
        parser.error("--adb-serial must be a hardware serial")
    token = validate_token(os.environ.get("PROJCAST_POWER_TOKEN"))
    previous_error = None
    while True:
        try:
            poll(args, token)
            previous_error = None
        except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired) as error:
            # TimeoutExpired can show the command line, so log only the executable.
            message = (f"{error.cmd[0]} timed out" if isinstance(error, subprocess.TimeoutExpired)
                       else str(error))
            if message != previous_error:
                print(message, file=sys.stderr)
            previous_error = message
        time.sleep(2)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(130)
    except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired) as error:
        sys.exit(str(error))

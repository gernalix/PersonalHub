#!/usr/bin/env python3
"""Structured client for the PersonalHub Data Bridge on the physical Pixel."""

from __future__ import annotations

import argparse
import base64
import binascii
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import resource
import socket
import stat
import struct
import subprocess
import sys
import tempfile

import android_target_preflight as android

REF = "FEDORA_PERSONALHUB_DATA_BRIDGE"
FIELD = "CLIENT_KEY_PKCS8_B64"
DOMAIN = b"PersonalHub Data Bridge v1\0"
MAX_REQUEST = 32 * 1024
MAX_RESPONSE = 512 * 1024
APP = "com.gernalix.personalhub"
COMMANDS = ("public-key", "pair", "status", "schema", "search", "read", "preview", "apply", "latest", "receipt", "verify", "undo", "geofence_history")
EXIT_CODES = {
    "invalid_request": 2, "unsupported_command": 2, "unsupported_action": 2,
    "unsupported_entity": 2, "duplicate_target": 2,
    "disabled": 3, "authentication": 3, "write_denied": 3, "credential_unavailable": 3, "wrong_profile": 3,
    "already_paired": 3, "invalid_key": 3, "merge_requires_own_operation": 2,
    "place_merge_conflict": 5, "undo_not_supported": 5,
    "device_unavailable": 4, "unavailable": 4, "database_unavailable": 4, "busy": 4,
    "indeterminate": 4, "timeout": 4, "response_too_large": 4,
    "stale": 5, "id_conflict": 5, "already_undone": 5, "undo_conflict": 5,
    "no_change": 5, "constraint": 5, "unsupported_record": 5, "unexpected_effect": 5,
    "not_found": 6, "verification_failed": 7,
}


class BridgeError(Exception):
    pass


def private_runtime() -> Path:
    directory = Path("/run/user") / str(os.getuid())
    try:
        info = directory.stat()
    except OSError:
        raise BridgeError("unavailable") from None
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise BridgeError("unavailable")
    return directory


@contextmanager
def private_key(encoded: str):
    try:
        key = base64.b64decode(encoded, validate=True)
        if not 120 <= len(key) <= 165:
            raise ValueError
    except (binascii.Error, ValueError):
        raise BridgeError("credential_unavailable") from None
    fd = os.memfd_create("ph-data-bridge", os.MFD_CLOEXEC)
    try:
        with os.fdopen(fd, "wb", closefd=False) as file:
            file.write(key)
        yield fd
    finally:
        os.close(fd)


def openssl(args: list[str], fd: int, data: bytes = b"") -> bytes:
    try:
        result = subprocess.run(
            ["/usr/bin/openssl", *args], input=data, capture_output=True, timeout=5,
            pass_fds=(fd,), check=True,
        )
        return result.stdout
    except (OSError, subprocess.SubprocessError):
        raise BridgeError("credential_unavailable") from None


def public_key(fd: int) -> dict:
    der = openssl(["pkey", "-inform", "DER", "-in", f"/proc/self/fd/{fd}", "-pubout", "-outform", "DER"], fd)
    fingerprint = hashlib.sha256(der).hexdigest()[:16]
    return {"public_key": base64.b64encode(der).decode(), "fingerprint": " ".join(
        fingerprint[offset:offset + 4] for offset in range(0, 16, 4)
    )}


def sign(fd: int, challenge: bytes, body: bytes) -> bytes:
    return openssl(["dgst", "-sha256", "-keyform", "DER", "-sign", f"/proc/self/fd/{fd}"],
                   fd, DOMAIN + challenge + body)


def read_exact(connection: socket.socket, length: int) -> bytes:
    result = bytearray()
    while len(result) < length:
        part = connection.recv(length - len(result))
        if not part:
            raise EOFError
        result.extend(part)
    return bytes(result)


def frame(message: bytes) -> bytes:
    return struct.pack(">I", len(message)) + message


def physical_adb() -> list[str]:
    if any(os.environ.get(name) for name in ("ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT")):
        raise BridgeError("device_unavailable")
    with android.operation_scope(6):
        devices, _ = android.list_devices(allow_recovery=False)
    pixels = [row for row in devices if row["kind"] == "pixel" and row["state"] == "device"]
    if not pixels:
        raise BridgeError("device_unavailable")
    adb = android.resolve_tool("adb")
    routes = [[adb, "-s", row["serial"]] for row in pixels]
    if any(adb_run(route, "shell", "getprop", "ro.product.device").strip() != b"akita" for route in routes):
        raise BridgeError("device_unavailable")
    if len(routes) == 1:
        return routes[0]
    # Wireless and USB may both advertise the same physical phone.
    identities = {adb_run(route, "shell", "getprop", "ro.boot.serialno").strip() for route in routes}
    if len(identities) != 1 or not next(iter(identities)):
        raise BridgeError("device_unavailable")
    return min(routes, key=lambda route: (":" in route[-1] or "._adb-" in route[-1], route[-1]))


def adb_run(prefix: list[str], *args: str, timeout: int = 8) -> bytes:
    try:
        return subprocess.run([*prefix, *args], capture_output=True, check=True, timeout=timeout).stdout
    except (OSError, subprocess.SubprocessError):
        raise BridgeError("device_unavailable") from None


def provider_error(result: bytes) -> BridgeError:
    code = re.fullmatch(rb"Result: Bundle\[\{code=([a-z_]+)\}\]\s*", result)
    return BridgeError(code[1].decode() if code and code[1].decode() in EXIT_CODES else "unavailable")


def pair(fd: int, package: str) -> dict:
    key = public_key(fd)
    result = adb_run(physical_adb(), "shell", "content", "call", "--user", "0", "--uri",
                     f"content://{package}.data-bridge", "--method", "stage_key_v1", "--arg", key["public_key"])
    if result.strip().decode("ascii", errors="replace") != f"Result: Bundle[{{fingerprint={key['fingerprint']}}}]":
        raise provider_error(result)
    return {"ok": True, "data": {"fingerprint": key["fingerprint"], "state": "awaiting_pixel_authorization"}}


def response_timeout(body: bytes) -> int:
    request = json.loads(body)
    changes = request.get("changes")
    if (request.get("cmd") in ("preview", "apply") and isinstance(changes, list) and len(changes) == 1
            and isinstance(changes[0], dict)
            and changes[0].get("action") in ("places.import_history", "places.revert_import_history")):
        return 130  # The device validates a consistent snapshot and rehearses on a copy.
    return 16


def exchange(fd: int, package: str, body: bytes) -> dict:
    prefix = physical_adb()
    result = adb_run(prefix, "shell", "content", "call", "--user", "0", "--uri",
                     f"content://{package}.data-bridge", "--method", "connect_v1")
    match = re.fullmatch(rb"Result: Bundle\[\{socket=(ph\.bridge\.[0-9a-f]{32})\}\]\s*", result)
    if not match:
        raise provider_error(result)

    with tempfile.TemporaryDirectory(prefix="phdb-", dir=private_runtime()) as directory:
        path = str(Path(directory) / "s")
        local = "localfilesystem:" + path
        adb_run(prefix, "forward", "--no-rebind", local, "localabstract:" + match[1].decode())
        sent = False
        try:
            with socket.socket(socket.AF_UNIX) as connection:
                connection.settimeout(response_timeout(body))
                connection.connect(path)
                challenge = read_exact(connection, 32)
                proof = sign(fd, challenge, body)
                sent = True
                connection.sendall(frame(proof) + frame(body))
                size = struct.unpack(">I", read_exact(connection, 4))[0]
                if not 0 < size <= MAX_RESPONSE:
                    raise ValueError
                response = json.loads(read_exact(connection, size))
                if not isinstance(response, dict) or type(response.get("ok")) is not bool:
                    raise ValueError
                if response["ok"] and "data" in response:
                    return response
                if not response["ok"] and response.get("error") in EXIT_CODES:
                    return response
                raise ValueError
        except (OSError, EOFError, ValueError):
            raise BridgeError("indeterminate" if sent else "unavailable") from None
        finally:
            try:
                adb_run(prefix, "forward", "--remove", local, timeout=3)
            except BridgeError:
                pass


def unique_object(pairs: list[tuple]) -> dict:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError
    return result


def payload(command: str, stdin) -> bytes:
    params = {}
    if command not in ("status", "schema", "latest"):
        try:
            raw = stdin.read(MAX_REQUEST + 1)
            if len(raw) > MAX_REQUEST:
                raise ValueError
            params = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
            if not isinstance(params, dict) or "cmd" in params:
                raise ValueError
        except (ValueError, RecursionError):
            raise BridgeError("invalid_request") from None
    try:
        body = json.dumps({**params, "cmd": command}, sort_keys=True, ensure_ascii=True,
                          separators=(",", ":"), allow_nan=False).encode()
    except (ValueError, RecursionError):
        raise BridgeError("invalid_request") from None
    if len(body) > MAX_REQUEST:
        raise BridgeError("invalid_request")
    return body


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise BridgeError("invalid_request")


def client_identity() -> str:
    # Leave stdin for the command payload. Never trust a stale inherited identity.
    os.environ.pop(FIELD, None)
    credential = Path.home() / ".local/bin/op-credential"
    env = {k: os.environ[k] for k in ("HOME", "USER", "LOGNAME", "LANG", "XDG_RUNTIME_DIR",
                                      "DBUS_SESSION_BUS_ADDRESS") if k in os.environ}
    try:
        result = subprocess.run(
            [str(credential), "--ref", REF, "--var", FIELD, "--", sys.executable,
             "-IBS", "-c", "import os,sys;sys.stdout.write(os.environ[sys.argv[1]])", FIELD],
            stdin=subprocess.DEVNULL, capture_output=True, env=dict(env, PATH="/usr/bin:/bin"),
            timeout=60, check=False,
        )
        if result.returncode == 0 and result.stdout:
            return result.stdout.decode("ascii")
    except (OSError, subprocess.SubprocessError, ValueError):
        pass
    raise BridgeError("credential_unavailable")


def start(argv: list[str]) -> dict:
    parser = Parser(description=__doc__, epilog="Pass command parameters as a JSON object on stdin.")
    parser.add_argument("command", choices=COMMANDS)
    parser.add_argument("--qa-package", help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    package = args.qa_package or APP
    if args.qa_package and not re.fullmatch(re.escape(APP) + r"\.qa[0-9]*", package):
        raise BridgeError("invalid_request")

    with private_key(client_identity()) as fd:
        if args.command == "public-key":
            return {"ok": True, "data": public_key(fd)}
        if args.command == "pair":
            return pair(fd, package)
        return exchange(fd, package, payload(args.command, sys.stdin.buffer))


def main(argv: list[str] | None = None) -> int:
    os.umask(0o077)
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    try:
        response = start(sys.argv[1:] if argv is None else argv)
    except BridgeError as error:
        response = {"ok": False, "error": str(error)}
    print(json.dumps(response, ensure_ascii=True, separators=(",", ":")))
    if response["ok"]:
        return 7 if isinstance(response["data"], dict) and response["data"].get("verified") is False else 0
    return EXIT_CODES.get(response["error"], 4)


if __name__ == "__main__":
    sys.exit(main())

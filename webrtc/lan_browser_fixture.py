"""Publish only three FFmpeg-generated test colors into localhost CMIP."""
from pathlib import Path
import json
import os
from contextlib import ExitStack
import socket
import subprocess
import sys
import time

from comma.media_contract import PRIMARY, SECONDARY
from comma.media_ipc_v3 import EncodedEnvelope
from zoompilot.h264_access_unit import parse_annex_b_units


def fixture(color):
    stream = subprocess.run([
        "ffmpeg", "-v", "error", "-f", "lavfi", "-i", f"color=c={color}:s=160x96:r=20",
        "-frames:v", "1", "-c:v", "libx264", "-profile:v", "baseline", "-level:v", "3.1", "-preset", "ultrafast",
        "-tune", "zerolatency", "-f", "h264", "pipe:1",
    ], check=True, capture_output=True, timeout=8).stdout
    units = parse_annex_b_units(stream)
    config = b"".join(nal for kind, nal in units if kind in (7, 8))
    picture = b"".join(nal for kind, nal in units if kind == 5)
    if not config or not picture:
        raise ValueError("missing synthetic AVC config or IDR")
    return config, picture


def mici_request(stage, request):
    """Use only the fixture's owner-local control socket; never log credentials."""
    socket_path = stage / "private" / "mici.sock"
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
        connection.settimeout(2)
        connection.connect(str(socket_path))
        connection.sendall((json.dumps(request, sort_keys=True, separators=(",", ":")) + "\n").encode())
        stream = connection.makefile("rb")
        raw = stream.readline(4097)
        stream.close()
    if not raw or len(raw) > 4096 or not raw.endswith(b"\n"):
        raise RuntimeError("synthetic MICI response was invalid")
    value = json.loads(raw)
    if not isinstance(value, dict):
        raise RuntimeError("synthetic MICI response was invalid")
    return value


def revoke_synthetic_viewer(stage):
    """Revoke only the fixture's sole paired viewer through owner-local MICI."""
    status = mici_request(stage, {"schema": 2, "action": "status"})
    devices = status.get("devices")
    if (status.get("ok") is not True or not isinstance(devices, list) or len(devices) != 1
            or not isinstance(devices[0], dict)):
        raise RuntimeError("expected exactly one synthetic paired viewer")
    device_id = devices[0].get("id")
    if not isinstance(device_id, str) or len(device_id) != 22:
        raise RuntimeError("synthetic viewer identifier was invalid")
    revoked = mici_request(stage, {"schema": 2, "action": "revoke_device", "device_id": device_id})
    if revoked.get("ok") is not True or revoked.get("devices") != []:
        raise RuntimeError("owner-local synthetic viewer revocation was rejected")
    fd = os.open(stage / "viewer-revoked", os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    os.close(fd)


def publish(stage):
    issue_local_pin(stage)
    frames = {feed: fixture(color) for feed, color in
              (("ui", "red"), ("wide", "green"), ("narrow", "blue"))}
    with ExitStack() as stack:
        lanes = {
            (feed, profile): stack.enter_context(
                socket.create_connection(("127.0.0.1", 8768), timeout=5))
            for feed in frames for profile in (PRIMARY, SECONDARY)
        }
        started = time.monotonic()
        sequence = 0
        revoke_handled = False
        while time.monotonic() - started < 180:
            if not revoke_handled and (stage / "revoke-viewer").exists():
                revoke_handled = True
                revoke_synthetic_viewer(stage)
            sequence += 1
            now = time.monotonic_ns()
            for feed, (config, payload) in frames.items():
                if feed == "wide" and (stage / "pause-wide").exists():
                    continue
                for profile in (PRIMARY, SECONDARY):
                    if profile == SECONDARY and sequence % 4 != 1:
                        continue
                    lanes[feed, profile].sendall(EncodedEnvelope(
                        feed_id=feed, profile=profile, kind="idr", clock_domain="monotonic_ns",
                        epoch="lan-browser-fixture", sequence=sequence, captured_at_ns=now,
                        config=config, payload=payload,
                    ).encode())
            time.sleep(0.05)


def issue_local_pin(stage):
    """Issue one synthetic-only PIN through the owner-local MICI socket."""
    response = mici_request(stage, {"schema": 2, "action": "set_enabled", "enabled": True})
    if response.get("ok") is not True or response.get("enabled") is not True:
        raise RuntimeError("synthetic MICI media admission failed")
    response = mici_request(stage, {"schema": 2, "action": "issue_pairing"})
    code, ttl = response.get("pair_code"), response.get("pair_expires_seconds")
    if (response.get("ok") is not True or not isinstance(code, str) or
            len(code) != 4 or not code.isascii() or not code.isdigit() or type(ttl) is not int or ttl != 120):
        raise RuntimeError("synthetic MICI pairing PIN was unavailable")
    fd = os.open(stage / "pair_pin", os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w") as output:
        output.write(code)


if __name__ == "__main__":
    publish(Path(sys.argv[1]))

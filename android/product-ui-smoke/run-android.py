"""Run product UI instrumentation in an explicit disposable API19 x86 QEMU guest."""

import argparse
from pathlib import Path
import re
import secrets
import shutil
import struct
import threading
import time
import subprocess
import sys
import tempfile
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "receiver-surface"))
from lan_guest_fixture import build, run
from lan_fixture import EncodedEnvelope
from comma.media_contract import PRIMARY, SECONDARY

SCREEN_NAMES = ("settings", "pairing", "main-video", "disconnected", "four-panes", "permission-denied")
PACKAGE = "io.github.dltkddnr04.commamirror.productuismoke"


def validate_png(data):
    """Accept only a complete, bounded PNG; never save adb error text as an image."""
    if not data.startswith(b"\x89PNG\r\n\x1a\n") or len(data) > 16 * 1024 * 1024:
        raise ValueError("Invalid screenshot PNG")
    offset = 8
    first = True
    while offset + 12 <= len(data):
        size = struct.unpack_from(">I", data, offset)[0]
        end = offset + 12 + size
        if end > len(data):
            break
        kind = data[offset + 4:offset + 8]
        body = data[offset + 8:offset + 8 + size]
        crc = struct.unpack_from(">I", data, offset + 8 + size)[0]
        if zlib.crc32(kind + body) & 0xffffffff != crc:
            break
        if first and (kind != b"IHDR" or size != 13 or not all(0 < n <= 8192 for n in struct.unpack_from(">II", body))):
            break
        first = False
        if kind == b"IEND":
            if size == 0 and end == len(data):
                return
            break
        offset = end
    raise ValueError("Incomplete screenshot PNG")


def collect_screens(serial, directory, stop, errors):
    """Only the fixed smoke package and fixed capture names are ever read."""
    adb = ["adb", "-s", serial]

    remote = "/data/local/tmp/comma-product-screen-" + secrets.token_hex(8)
    created = False

    def command(*args, check=True):
        return subprocess.run(adb + list(args), check=check, capture_output=True, timeout=8).stdout

    try:
        for name in SCREEN_NAMES:
            while not stop.is_set():
                # The fixture installs the package after boot. A missing package
                # during polling is expected on older and newer adb versions.
                found = command("shell", f"run-as {PACKAGE} sh -c 'test -f files/screen-{name} && echo SCREEN_REQUEST'", check=False)
                if b"SCREEN_REQUEST" in found:
                    if name in ("settings", "pairing"):
                        source = f"/data/data/{PACKAGE}/files/screen-{name}.png"
                    else:
                        if not created:
                            if b"SCREEN_DIR_OK" not in command("shell", f"mkdir -m 700 {remote} && echo SCREEN_DIR_OK"):
                                raise ValueError("Cannot create disposable screenshot directory")
                            created = True
                        source = f"{remote}/{name}.png"
                        if b"SCREEN_CAPTURE_OK" not in command("shell", f"screencap -p {source} && echo SCREEN_CAPTURE_OK"):
                            raise ValueError("Emulator screenshot failed")
                    local = directory / f"{name}.png"
                    command("pull", source, str(local))
                    if local.stat().st_size > 16 * 1024 * 1024:
                        raise ValueError("Screenshot too large")
                    data = local.read_bytes()
                    validate_png(data)
                    if b"SCREEN_ACK_OK" not in command("shell", f"run-as {PACKAGE} sh -c 'umask 077; : > files/screen-{name}-ack && echo SCREEN_ACK_OK'"):
                        raise ValueError("Screenshot acknowledgement failed")
                    break
                stop.wait(0.15)
            else:
                return
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        errors.append(type(error).__name__)
    finally:
        if created:
            try:
                command("shell", f"rm -rf {remote}")
            except (OSError, subprocess.SubprocessError):
                errors.append("ScreenshotCleanupFailed")


def run_with_screens(args, stage):
    directory = stage / "screens"
    directory.mkdir()
    stop = threading.Event()
    errors = []
    worker = threading.Thread(target=collect_screens, args=(args.serial, directory, stop, errors), daemon=True)
    worker.start()
    try:
        run(args, stage, product_ui=True, three_feeds=True, simultaneous_thumbnails=True)
    finally:
        stop.set()
        worker.join(10)
    if worker.is_alive() or errors or {p.name for p in directory.iterdir()} != {f"{n}.png" for n in SCREEN_NAMES}:
        raise ValueError("Synthetic screenshot collection failed")
    if args.screenshots:
        destination = Path(args.screenshots)
        destination.mkdir()  # Never overwrite an existing directory.
        for name in SCREEN_NAMES:
            shutil.copyfile(directory / f"{name}.png", destination / f"{name}.png")
    print("ANDROID_PRODUCT_UI_SCREENSHOTS_PASS", flush=True)


def color_fixture(stage, feed, color, profile=PRIMARY):
    encoded = subprocess.check_output([
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
        f"color=c={color}:s=64x48:r=1", "-frames:v", "1", "-pix_fmt", "yuv420p",
        "-threads", "1", "-c:v", "libx264", "-profile:v", "baseline", "-level:v", "3.1",
        "-preset", "ultrafast", "-tune", "zerolatency", "-x264-params", "repeat-headers=1",
        "-f", "h264", "pipe:1",
    ], timeout=10)
    units = [unit for unit in re.split(rb"\x00\x00(?:\x00)?\x01", encoded) if unit]
    config = b"".join(b"\x00\x00\x00\x01" + unit for unit in units if unit[0] & 31 in {7, 8})
    idr = b"".join(b"\x00\x00\x00\x01" + unit for unit in units if unit[0] & 31 == 5)
    if not config or not idr:
        raise ValueError("Missing synthetic H.264 configuration or keyframe")
    value = EncodedEnvelope(feed, profile, "idr", "monotonic_ns", "synthetic-lan",
                            1, time.monotonic_ns(), config, idr).encode()
    if profile == PRIMARY:
        filename = "fixture.cmip" if feed == "ui" else f"fixture-{feed}.cmip"
    elif profile == SECONDARY:
        filename = f"fixture-secondary-{feed}.cmip"
    else:
        raise ValueError("Unsupported fixture profile")
    (stage / filename).write_bytes(value)



def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--sdk", required=True)
    parser.add_argument("--legacy-qemu-eth0", action="store_true")
    parser.add_argument("--simultaneous-thumbnails", action="store_true",
                        help="opt into the isolated three-Surface decoder-capacity test")
    parser.add_argument("--screenshots", help="new output directory for synthetic PNGs (requires simultaneous mode)")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-[0-9]+", args.serial):
        parser.error("Only an explicit emulator serial is accepted")
    if args.screenshots and not args.simultaneous_thumbnails:
        parser.error("Screenshots require simultaneous mode")
    try:
        with tempfile.TemporaryDirectory(prefix="comma-product-ui-") as directory:
            stage = Path(directory)
            build(stage)
            color_fixture(stage, "ui", "red")
            color_fixture(stage, "wide", "lime")
            color_fixture(stage, "narrow", "blue")
            color_fixture(stage, "ui", "red", SECONDARY)
            color_fixture(stage, "wide", "lime", SECONDARY)
            color_fixture(stage, "narrow", "blue", SECONDARY)
            if args.simultaneous_thumbnails:
                run_with_screens(args, stage)
            else:
                run(args, stage, product_ui=True, three_feeds=True)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(f"Product UI guest fixture failed: {error}")


if __name__ == "__main__":
    main()

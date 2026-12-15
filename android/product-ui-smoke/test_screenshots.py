import importlib.util
from pathlib import Path
import struct
import tempfile
import threading
import unittest
from unittest.mock import patch
from types import SimpleNamespace
import zlib

spec = importlib.util.spec_from_file_location("product_ui_runner", Path(__file__).with_name("run-android.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xffffffff)


class ScreenshotTests(unittest.TestCase):
    def test_complete_png_only(self):
        png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
               + chunk(b"IDAT", zlib.compress(b"\x00\xff\x00\x00")) + chunk(b"IEND", b""))
        runner.validate_png(png)
        for invalid in (b"adb error", png[:-1], png + b"extra", png[:30] + b"bad" + png[33:]):
            with self.subTest(invalid=invalid[:12]), self.assertRaises(ValueError):
                runner.validate_png(invalid)

    def test_fixed_capture_set(self):
        self.assertEqual(runner.SCREEN_NAMES, ("settings", "pairing", "main-video", "disconnected",
                                               "four-panes", "permission-denied"))

    def test_capture_acknowledges_only_valid_pngs(self):
        png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
               + chunk(b"IDAT", zlib.compress(b"\x00\xff\x00\x00")) + chunk(b"IEND", b""))
        calls = []

        def command(argv, **kwargs):
            calls.append(argv)
            if "pull" in argv:
                Path(argv[-1]).write_bytes(png)
            return SimpleNamespace(stdout=b"SCREEN_REQUEST SCREEN_DIR_OK SCREEN_CAPTURE_OK SCREEN_ACK_OK")

        with tempfile.TemporaryDirectory() as directory, patch.object(runner.subprocess, "run", side_effect=command):
            errors = []
            runner.collect_screens("emulator-5554", Path(directory), threading.Event(), errors)
            self.assertEqual(errors, [])
            self.assertEqual({p.name for p in Path(directory).iterdir()}, {n + ".png" for n in runner.SCREEN_NAMES})
            self.assertEqual(sum("-ack && echo SCREEN_ACK_OK" in a for call in calls for a in call), 6)
        def invalid_command(argv, **kwargs):
            if "pull" in argv:
                Path(argv[-1]).write_bytes(b"invalid")
            return SimpleNamespace(stdout=b"SCREEN_REQUEST")

        with tempfile.TemporaryDirectory() as directory, patch.object(runner.subprocess, "run", side_effect=invalid_command):
            errors = []
            runner.collect_screens("emulator-5554", Path(directory), threading.Event(), errors)
            self.assertEqual(errors, ["ValueError"])


if __name__ == "__main__":
    unittest.main()

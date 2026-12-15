import importlib.util
from pathlib import Path
import struct
import tempfile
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
        self.assertEqual(runner.SCREEN_NAMES, ("discovery", "pairing", "main-video", "mirroring-off", "disconnected", "settings",
                                               "four-panes", "permission-denied"))

    def test_capture_acknowledges_only_valid_pngs(self):
        png = (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
               + chunk(b"IDAT", zlib.compress(b"\x00\xff\x00\x00")) + chunk(b"IEND", b""))
        from unittest.mock import Mock
        guest = Mock(adb=["adb"])
        guest.shell.return_value = ("", 0)

        def play(*args, screenshots, **kwargs):
            for _ in runner.SCREEN_NAMES:
                screenshots(guest, "example.smoke", "/test")

        with tempfile.TemporaryDirectory() as tmp, patch.object(runner, "run", side_effect=play), \
                patch.object(runner.subprocess, "run", side_effect=lambda cmd, **kw: Path(cmd[-1]).write_bytes(png)):
            out = Path(tmp) / "screens"
            runner.run_with_screens(SimpleNamespace(screenshots=out), Path(tmp))
            self.assertEqual({p.name for p in out.iterdir()}, {n + ".png" for n in runner.SCREEN_NAMES})
            commands = [call.args[0] for call in guest.shell.call_args_list]
            self.assertEqual(sum("-ack" in cmd for cmd in commands), len(runner.SCREEN_NAMES))
            self.assertEqual(sum("screencap" in cmd for cmd in commands), len(runner.SCREEN_NAMES) - 2)


if __name__ == "__main__":
    unittest.main()

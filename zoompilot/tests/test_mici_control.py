import importlib.util
from pathlib import Path
import sys
import socket
import struct
import threading
import time
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import patch

from zoompilot import mici_control


def feed_ingress(ui=None, wide=None, narrow=None):
    def row(feed, values):
        values = values or {}
        return {
            "feed": feed,
            "primary_ingress_fps": values.get("primary_ingress_fps"),
            "primary_frame_age_ms": values.get("primary_frame_age_ms"),
            "secondary_ingress_fps": values.get("secondary_ingress_fps"),
            "secondary_frame_age_ms": values.get("secondary_frame_age_ms"),
        }
    return [row("ui", ui), row("wide", wide), row("narrow", narrow)]


def response(**overrides):
    value = {
        "schema": 2, "ok": True, "enabled": False, "service_ready": True,
        "publisher_connected": False, "active_viewers": 0,
        "interface": None, "bind_address": None, "feed_ingress": feed_ingress(),
        "last_error": None,
        "pairing_active": False, "devices": [], "pair_code": "",
        "pair_expires_seconds": 0,
    }
    value.update(overrides)
    return value


class MiciControlTests(unittest.TestCase):
    def test_strict_response_schema_and_unmeasured_values(self):
        self.assertEqual(mici_control._validate_response(response()), response())
        invalid_rates = feed_ingress(ui={"primary_ingress_fps": float("nan"), "primary_frame_age_ms": 1})
        invalid_ages = feed_ingress(wide={"secondary_ingress_fps": 1.0, "secondary_frame_age_ms": True})
        wrong_order = feed_ingress()
        wrong_order[0], wrong_order[1] = wrong_order[1], wrong_order[0]
        for value in (response(extra="x"), response(schema=1), response(feed_ingress=invalid_rates),
                      response(feed_ingress=wrong_order),
                      response(active_viewers=-1), response(feed_ingress=invalid_ages),
                      response(feed_ingress=feed_ingress(wide={"primary_frame_age_ms": -1})),
                      response(feed_ingress=feed_ingress(narrow={"secondary_ingress_fps": 1.0})),
                      response(interface="bad\nvalue"),
                      response(pair_code="12-345678", pair_expires_seconds=60),
                      response(devices=[{"id": "x" * 22, "created_at": True, "label": "bad", "scope": "ui", "policy_revision": 0}]),
                      response(devices=[{"id": "A" * 22, "created_at": 1, "label": "bad\nname", "scope": "ui", "policy_revision": 0}]),
                      response(devices=[{"id": "A" * 22, "created_at": 1, "label": "Viewer", "scope": "invalid", "policy_revision": 0}]),
                      response(pair_code="1234", pair_expires_seconds=60),
                      response(pairing_active=True, pair_code="12345678", pair_expires_seconds=60)):
            with self.subTest(value=value), self.assertRaises(mici_control.ControlError):
                mici_control._validate_response(value)
        managed = feed_ingress() + [dict(feed_ingress()[0], feed="driver")]
        self.assertTrue(mici_control._validate_response(response(driver_enabled=True, feed_ingress=managed))["driver_enabled"])
        with self.assertRaises(mici_control.ControlError):
            mici_control._validate_response(response(driver_enabled=True))
        with self.assertRaises(mici_control.ControlError):
            mici_control._validate_response(response(driver_enabled=1))
        old_age = (1 << 63) - 1
        self.assertEqual(mici_control._validate_response(response(
            feed_ingress=feed_ingress(ui={"primary_frame_age_ms": old_age}))),
            response(feed_ingress=feed_ingress(ui={"primary_frame_age_ms": old_age})))

    def test_async_toggle_only_changes_applied_state_after_sender_ack(self):
        toggle_started = threading.Event()
        release_toggle = threading.Event()

        def exchange(action, enabled=None, device_id=None, target=None, *, path):
            if action == "status":
                return response()
            toggle_started.set()
            if not release_toggle.wait(1.0):
                raise TimeoutError("test response timed out")
            return response(enabled=enabled)

        client = mici_control.MiciControlClient(path="unused", clock=lambda: 10.0)
        try:
            with patch.object(mici_control, "_exchange", side_effect=exchange):
                self.assertIsNone(client.poll())
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.state is None:
                    client.poll()
                    time.sleep(0.005)
                self.assertEqual(client.state["enabled"], False)
                self.assertTrue(client.set_enabled(True))
                self.assertTrue(toggle_started.wait(1.0))
                self.assertTrue(client.pending)
                self.assertFalse(client.state["enabled"])
                release_toggle.set()
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.pending:
                    client.poll()
                    time.sleep(0.005)
                client.poll()
                self.assertFalse(client.pending)
                self.assertTrue(client.state["enabled"])
        finally:
            release_toggle.set()
            client.close()

    def test_reenter_while_previous_pair_request_is_in_flight(self):
        started, release = threading.Event(), threading.Event()
        calls = []

        def exchange(action, *, path):
            if action != "status":
                calls.append(action)
            if action == "issue_pairing":
                started.set()
                if not release.wait(1):
                    raise TimeoutError
                return response(pairing_active=True, pair_code="0123", pair_expires_seconds=120)
            return response(pairing_active=bool(calls))

        def ready():
            client = mici_control.MiciControlClient(path="unused")
            client.poll()
            client._future.result(timeout=1)
            self.assertTrue(client.issue_pairing())
            return client

        with patch.object(mici_control, "_exchange", side_effect=exchange):
            first = ready()
            self.assertTrue(started.wait(1))
            first.close(revoke_pairing=True)
            second = ready()
            release.set()
            second._future.result(timeout=1)
            second.poll()
            self.assertEqual(second.pair_code, "0123")
            self.assertEqual(calls, ["issue_pairing", "revoke_pairing", "issue_pairing"])
            second.close()

    def test_pair_code_is_one_time_ui_state_and_expires_without_logging(self):
        now = [0.0]
        block_pair = threading.Event()
        release_pair = threading.Event()
        actions = []

        def exchange(action, enabled=None, device_id=None, *, path):
            actions.append((action, enabled, device_id))
            if action == "issue_pairing":
                block_pair.set()
                if not release_pair.wait(1.0):
                    raise TimeoutError("test pairing response timed out")
                return response(pairing_active=True, pair_code="4827",
                                pair_expires_seconds=120)
            return response()

        client = mici_control.MiciControlClient(path="unused", clock=lambda: now[0])
        try:
            with patch.object(mici_control, "_exchange", side_effect=exchange):
                client.poll()
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.state is None:
                    client.poll()
                    time.sleep(0.005)
                started = time.monotonic()
                self.assertTrue(client.issue_pairing())
                self.assertLess(time.monotonic() - started, 0.1)
                self.assertTrue(block_pair.wait(1.0))
                release_pair.set()
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.busy:
                    client.poll()
                    time.sleep(0.005)
                client.poll()
                self.assertEqual(client.pair_code, "4827")
                self.assertEqual(client.pair_expires_seconds, 120)
                # The code is intentionally exposed only via the MICI UI property;
                # no logger or diagnostic string is produced by the client.
                self.assertIsNone(client.error)
                self.assertEqual(actions[-1], ("issue_pairing", None, None))
                now[0] = 120.0
                self.assertIsNone(client.pair_code)
                self.assertEqual(client.pair_expires_seconds, 0)
        finally:
            release_pair.set()
            client.close()

    def test_revoke_device_sends_only_selected_identifier(self):
        captured = []

        def exchange(action, enabled=None, device_id=None, target=None, *, path):
            captured.append((action, device_id))
            if action == "status":
                return response()
            return response(devices=[])

        client = mici_control.MiciControlClient(path="unused", clock=lambda: 0.0)
        try:
            with patch.object(mici_control, "_exchange", side_effect=exchange):
                client.poll()
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.state is None:
                    client.poll()
                    time.sleep(0.005)
                device_id = "A" * 22
                self.assertTrue(client.revoke_device(device_id))
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.busy:
                    client.poll()
                    time.sleep(0.005)
                client.poll()
            self.assertIn(("revoke_device", device_id), captured)
        finally:
            client.close()

    def test_device_field_updates_are_bounded_and_scope_uses_compare_and_set(self):
        captured = []

        def exchange(action, enabled=None, device_id=None, label=None, scope=None, expected_scope=None,
                     expected_revision=None, target=None, *, path):
            captured.append((action, device_id, label, scope, expected_scope, expected_revision))
            return response()

        client = mici_control.MiciControlClient(path="unused", clock=lambda: 0.0)
        try:
            with patch.object(mici_control, "_exchange", side_effect=exchange):
                client.poll()
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.state is None:
                    client.poll()
                    time.sleep(0.005)
                self.assertFalse(client.set_device_label("A" * 22, "bad\nlabel"))
                self.assertTrue(client.set_device_label("A" * 22, "Front tablet"))
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.busy:
                    client.poll()
                    time.sleep(0.005)
                self.assertIn(("set_device_label", "A" * 22, "Front tablet", None, None, None), captured)
                self.assertTrue(client.set_device_scope("A" * 22, "ui", 7, "road"))
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.busy:
                    client.poll()
                    time.sleep(0.005)
                self.assertIn(("set_device_scope", "A" * 22, None, "road", "ui", 7), captured)
        finally:
            client.close()

    def test_unready_sender_rejects_toggle_and_operations_are_serialized(self):
        block = threading.Event()
        calls = []

        def exchange(action, enabled=None, device_id=None, target=None, *, path):
            calls.append(action)
            if action == "status":
                block.wait(1.0)
                return response(service_ready=False)
            return response(enabled=enabled)

        client = mici_control.MiciControlClient(path="unused", clock=lambda: 0.0)
        try:
            with patch.object(mici_control, "_exchange", side_effect=exchange):
                client.poll()
                for _ in range(5):
                    client.poll()
                self.assertEqual(calls, ["status"])
                self.assertFalse(client.set_enabled(True))
                block.set()
                deadline = time.monotonic() + 1
                while time.monotonic() < deadline and client.pending:
                    client.poll()
                    time.sleep(0.005)
                client.poll()
                self.assertFalse(client.set_enabled(True))
                self.assertEqual(calls, ["status"])
        finally:
            block.set()
            client.close()

    def test_peer_credentials_are_checked_on_local_socket(self):
        class FakeConnection:
            def getsockopt(self, _level, _option, _size):
                return struct.pack("3i", 123, mici_control.os.getuid(), 456)

        with patch.object(mici_control.socket, "SO_PEERCRED", 123, create=True):
            self.assertEqual(mici_control._peer_uid(FakeConnection()), mici_control.os.getuid())

    def test_native_panel_hierarchy_and_confirmed_scope(self):
        class NavScroller:
            def __init__(self):
                self._scroller = SimpleNamespace(add_widgets=lambda _items: None, add_widget=lambda _item: None)
            def _update_state(self): pass
            def _render(self, _rect): pass
            def show_event(self): pass
            def hide_event(self): pass

        class Button:
            def __init__(self, text, value="", **_kwargs):
                self.text, self.value, self.enabled = text, value, True
            def set_click_callback(self, cb): self.callback = cb
            def set_text(self, text): self.text = text
            def set_value(self, value): self.value = value
            def set_enabled(self, value): self.enabled = value
            def set_visible(self, value): self.visible = value

        class Toggle(Button):
            def __init__(self, *args, toggle_callback=None, **kwargs):
                super().__init__(*args, **kwargs)
                self.callback = toggle_callback
            def set_checked(self, value): self.checked = value

        class Client:
            def __init__(self):
                self.applied = response(enabled=False)
                self.busy = False
                self.pair_code = None
                self.pair_expires_seconds = 0
                self.actions = []
                self.closed_with_revoke = None
            def poll(self): return self.applied
            def set_enabled(self, value): self.actions.append(("enabled", value))
            def issue_pairing(self): self.actions.append(("pair",)); return True
            def revoke_pairing(self): self.actions.append(("cancel",))
            def set_device_scope(self, *args): self.actions.append(("scope", *args))
            def revoke_device(self, *args): self.actions.append(("revoke", *args)); return True
            def close(self, **kwargs): self.closed_with_revoke = kwargs.get("revoke_pairing", False)

        class Confirmation:
            def __init__(self, title, icon, confirm_callback, **kwargs):
                self.title, self.confirm = title, confirm_callback
                self.kwargs = kwargs
                self._slider = SimpleNamespace(reset=lambda: None)
            def render(self, _rect): pass
            def _update_state(self): pass

        class Label:
            def __init__(self, text, **_kwargs): self.text = text
            def set_text(self, text): self.text = text
            def render(self, _rect): pass

        modules = {}
        for name in ("openpilot", "openpilot.system", "openpilot.system.ui", "openpilot.system.ui.widgets",
                     "openpilot.system.ui.lib", "openpilot.selfdrive", "openpilot.selfdrive.ui",
                     "openpilot.selfdrive.ui.mici", "openpilot.selfdrive.ui.mici.widgets"):
            modules[name] = ModuleType(name)
            modules[name].__path__ = []
        for name, attrs in {
            "openpilot.system.ui.widgets.scroller": {"NavScroller": NavScroller},
            "openpilot.system.ui.widgets.label": {"UnifiedLabel": Label},
            "openpilot.selfdrive.ui.mici.widgets.button": {"BigButton": Button, "BigToggle": Toggle},
            "openpilot.system.ui.lib.application": {
                "FontWeight": SimpleNamespace(DISPLAY=1, MEDIUM=2),
                "TextAlignment": SimpleNamespace(CENTER=1),
                "TextAlignmentVertical": SimpleNamespace(MIDDLE=1),
            },
            "openpilot.system.ui.lib.zoompilot_mici_control": {"MiciControlClient": Client},
            "openpilot.system.ui.lib.zoompilot_capture": {"protect_frame": lambda: protected.append(True)},
            "openpilot.selfdrive.ui.mici.widgets.dialog": {"BigConfirmationDialog": Confirmation},
        }.items():
            module = ModuleType(name)
            module.__dict__.update(attrs)
            modules[name] = module
        dialogs, protected, popped_to = [], [], []
        app = ModuleType("openpilot.system.ui.lib.application")
        app.gui_app = SimpleNamespace(push_widget=dialogs.append, texture=lambda *_: None,
                                       pop_widgets_to=lambda page, instant: popped_to.append(page) if instant else None)
        app.FontWeight = SimpleNamespace(DISPLAY=1, MEDIUM=2)
        app.TextAlignment = SimpleNamespace(CENTER=1)
        app.TextAlignmentVertical = SimpleNamespace(MIDDLE=1)
        modules[app.__name__] = app
        raylib = ModuleType("raylib_nb")
        raylib.Rectangle = lambda *args: args
        modules["raylib_nb"] = raylib
        spec = importlib.util.spec_from_file_location("mici_panel_under_test",
            Path(__file__).resolve().parents[1] / "mici_panel.py")
        panel = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, modules):
            spec.loader.exec_module(panel)
            main = panel.CommaMirrorLayout()
            main.show_event()
            main._update_state()
            self.assertFalse(main._mirroring.checked)
            main._mirroring.callback(True)
            self.assertEqual(main._client.actions, [("enabled", True)])
            main._update_state()
            self.assertFalse(main._mirroring.checked)
            main._pair.callback()
            pair = dialogs.pop()
            pair.show_event()
            pair._client.applied = response(interface="wlan0", bind_address="192.168.1.2:8769")
            pair._update_state()
            pair._update_state()
            self.assertEqual(pair._client.actions, [("pair",)])
            pair._client.applied.update(pairing_active=True, pair_code="4827", pair_expires_seconds=120)
            pair._client.pair_code, pair._client.pair_expires_seconds = "4827", 120
            pair._update_state()
            self.assertEqual("4827", pair._pin_label.text)
            self.assertEqual("02:00", pair._timer_label.text)
            pair._rect = SimpleNamespace(x=0, y=0, width=1920, height=720)
            pair._render(None)
            self.assertTrue(protected)
            pair_client = pair._client
            pair.hide_event()
            self.assertTrue(pair_client.closed_with_revoke)
            first, second = "A" * 22, "B" * 22
            devices = [{"id": first, "label": "Tablet", "scope": "road", "policy_revision": 7},
                       {"id": second, "label": "Phone", "scope": "road", "policy_revision": 3}]
            listing = panel.DevicesPage()
            listing.show_event()
            listing._client.applied = response(devices=[])
            listing._update_state()
            listing._client.applied = response(devices=devices)
            listing._update_state()
            self.assertEqual([r.text for r in listing._rows[:2]], ["Tablet", "Phone"])
            listing._rows[0].callback()
            detail = dialogs.pop()
            self.assertEqual(detail._id, first)
            detail.show_event()
            detail._client.applied = response(devices=devices, driver_enabled=False)
            detail._update_state()
            detail._cabin.callback(True)
            self.assertEqual(detail._client.actions[-1], ("scope", first, "road", 7, "driver"))
            devices[0]["scope"] = "driver"
            detail._update_state()
            self.assertEqual(detail._cabin.value, "Paused / RecordFront")
            detail._cabin.callback(False)
            self.assertEqual(detail._client.actions[-1], ("scope", first, "driver", 7, "road"))
            detail._client.applied["driver_enabled"] = True
            detail._cabin.callback(False)
            self.assertEqual(detail._client.actions[-1], ("scope", first, "driver", 7, "road"))
            detail._forget.callback()
            forget = dialogs.pop()
            self.assertEqual(forget.title, "Slide to forget")
            forget.confirm()
            self.assertEqual(detail._client.actions[-1], ("revoke", first))
            self.assertTrue(forget.kwargs["red"])
            self.assertFalse(forget.kwargs["exit_on_confirm"])
            forget._client.applied = response(ok=False, devices=[])
            forget._update_state()
            self.assertFalse(popped_to)
            forget._client.applied = response(devices=devices)
            forget.confirm()
            forget._client.applied["devices"] = [devices[1]]
            forget._update_state()
            self.assertEqual(popped_to, [listing])
            self.assertEqual(listing._rows[0].text, "Phone")
            listing.apply_devices(response(devices=[]))
            self.assertTrue(listing._empty.visible)
            for page in (main, pair, listing, detail):
                page.hide_event()


if __name__ == "__main__":
    unittest.main()

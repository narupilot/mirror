"""Optional native MICI controls for the already-running sender."""

from __future__ import annotations

from openpilot.system.ui.widgets.scroller import NavScroller
from openpilot.system.ui.widgets.label import UnifiedLabel
from openpilot.system.ui.lib.application import FontWeight, TextAlignment, TextAlignmentVertical
import raylib_nb as rl
from openpilot.selfdrive.ui.mici.widgets.button import BigButton, BigToggle
from openpilot.selfdrive.ui.mici.widgets.dialog import BigConfirmationDialog
from openpilot.system.ui.lib.application import gui_app

try:
  from openpilot.system.ui.lib.zoompilot_mici_control import MiciControlClient
  from openpilot.system.ui.lib.zoompilot_capture import protect_frame
except Exception:
  MiciControlClient = None
  # No pairing or panel construction without the capture privacy gate.
  def protect_frame():
    pass


def update_value(button: BigButton, value: str):
  # Native BigButton.set_value recomputes label layout, even for identical text.
  if button.value != value:
    button.set_value(value)


class MirrorPage(NavScroller):
  def __init__(self):
    super().__init__()
    self._client = None
    self._revoke_pairing_on_hide = False
    if MiciControlClient is None:
      raise RuntimeError("Mirror controls unavailable")

  def show_event(self):
    super().show_event()
    if self._client is None:
      try:
        self._client = MiciControlClient()
      except Exception:
        self._client = None

  @staticmethod
  def open_page(page, *args):
    try:
      gui_app.push_widget(page(*args))
    except Exception:
      # Optional Mirror navigation must not interrupt stock rendering.
      return

  def hide_event(self):
    super().hide_event()
    client, self._client = self._client, None
    if client is not None:
      client.close(revoke_pairing=self._revoke_pairing_on_hide)

  def _render(self, rect):
    # The capture hook drops this complete rendered frame, including PINs.
    protect_frame()
    super()._render(rect)

  def _state(self):
    state = self._client.poll() if self._client is not None else None
    return state if state and state.get("ok") is True else {}

  def _device(self, state, device_id):
    return next((d for d in state.get("devices", []) if d["id"] == device_id), None)


class CommaMirrorLayout(MirrorPage):
  def __init__(self):
    super().__init__()
    self._mirroring = BigToggle("mirroring", "Unavailable", toggle_callback=self._toggle)
    self._pair = BigButton("pair device", "")
    self._pair.set_click_callback(lambda: self.open_page(PairPage))
    self._devices = BigButton("devices", "")
    self._devices.set_click_callback(lambda: self.open_page(DevicesPage))
    self._scroller.add_widgets([self._mirroring, self._pair, self._devices])

  def _toggle(self, _checked):
    state = self._state()
    if (self._client is not None and not self._client.busy
        and state.get("service_ready") is True and type(state.get("enabled")) is bool):
      self._client.set_enabled(not state["enabled"])

  def _update_state(self):
    super()._update_state()
    state = self._state()
    enabled = state.get("enabled")
    self._mirroring.set_checked(enabled is True)
    value = "On" if enabled is True else "Off" if enabled is False else "Unavailable"
    if enabled is True and not state.get("bind_address"):
      value = "On / Wi-Fi needed"
    update_value(self._mirroring, value)
    self._mirroring.set_enabled(bool(state.get("service_ready") and type(enabled) is bool
                                   and self._client is not None and not self._client.busy))
    update_value(self._devices, str(len(state["devices"])) if state else "--")
    self._devices.set_enabled(bool(state))
    self._pair.set_enabled(bool(state))


class PairPage(MirrorPage):
  def __init__(self):
    super().__init__()
    self._revoke_pairing_on_hide = True
    self._initial = True
    self._pin_label = UnifiedLabel("----", font_size=112, font_weight=FontWeight.DISPLAY,
                                   alignment=TextAlignment.CENTER,
                                   alignment_vertical=TextAlignmentVertical.MIDDLE,
                                   wrap_text=False)
    self._timer_label = UnifiedLabel("--:--", font_size=36, font_weight=FontWeight.MEDIUM,
                                     alignment=TextAlignment.CENTER,
                                     alignment_vertical=TextAlignmentVertical.MIDDLE,
                                     wrap_text=False)

  def _update_state(self):
    super()._update_state()
    state = self._state()
    active = state.get("pairing_active") is True
    code = self._client.pair_code if self._client is not None else None
    if (self._initial and self._client is not None and not self._client.busy
        and state.get("interface") and state.get("bind_address")):
      # A previous page may still be closing. Issue replaces any old lease.
      if self._client.issue_pairing():
        self._initial = False
    self._pin_label.set_text(code if active and code else "----")
    remaining = self._client.pair_expires_seconds if active and self._client is not None else 0
    self._timer_label.set_text(f"{remaining // 60:02d}:{remaining % 60:02d}" if remaining else "--:--")

  def _render(self, rect):
    protect_frame()
    NavScroller._render(self, rect)
    width, height = self._rect.width, self._rect.height
    self._pin_label.render(rl.Rectangle(self._rect.x, self._rect.y + height * 0.25, width, height * 0.42))
    self._timer_label.render(rl.Rectangle(self._rect.x, self._rect.y + height * 0.78, width, height * 0.12))


class ForgetDeviceDialog(BigConfirmationDialog):
  def __init__(self, client, device_id, devices_page):
    self._client, self._device_id, self._devices_page = client, device_id, devices_page
    self._pending = False
    icon = gui_app.texture("icons_mici/settings/network/new/trash.png", 54, 64)
    super().__init__("Slide to forget", icon, confirm_callback=self._forget, exit_on_confirm=False, red=True)

  def _forget(self):
    self._pending = self._client.revoke_device(self._device_id)
    if not self._pending:
      self._slider.reset()

  def _update_state(self):
    super()._update_state()
    if not self._pending:
      return
    state = self._client.poll()
    if self._client.busy:
      return
    self._pending = False
    if state and state["ok"] and not any(device["id"] == self._device_id for device in state["devices"]):
      self._devices_page.apply_devices(state)
      gui_app.pop_widgets_to(self._devices_page, instant=True)
    else:
      self._slider.reset()


class DevicesPage(MirrorPage):
  def __init__(self):
    super().__init__()
    self._shown = None
    self._empty = BigButton("no devices", "")
    self._empty.set_enabled(False)
    self._rows = [BigButton("", "") for _ in range(16)]
    for row in self._rows:
      row.set_visible(False)
    self._scroller.add_widgets([*self._rows, self._empty])

  def _update_state(self):
    super()._update_state()
    self.apply_devices(self._state())

  def apply_devices(self, state):
    devices = state.get("devices", [])
    shown = (bool(state), state.get("driver_enabled"), tuple((d["id"], d["label"], d["scope"]) for d in devices))
    if self._shown == shown:
      return
    self._shown = shown
    self._empty.set_visible(not devices)
    if not devices:
      self._empty.set_text("no devices" if state else "unavailable")
    for index, row in enumerate(self._rows):
      row.set_visible(index < len(devices))
      if index < len(devices):
        device = devices[index]
        row.set_text(device["label"])
        row.set_value("Cabin cam on" if device["scope"] == "driver" and state.get("driver_enabled") is True
                      else "Viewing only")
        row.set_click_callback(lambda device_id=device["id"]: self.open_page(DevicePage, device_id, self))


class DevicePage(MirrorPage):
  def __init__(self, device_id, devices_page):
    super().__init__()
    self._id = device_id
    self._devices_page = devices_page
    self._name = BigButton("name", "--")
    self._name.set_click_callback(self._rename)
    self._cabin = BigToggle("cabin cam", "Off", toggle_callback=self._cabin_toggle)
    self._forget = BigButton("forget device", "")
    self._forget.set_click_callback(self._revoke)
    self._scroller.add_widgets([self._name, self._cabin, self._forget])

  def _record(self):
    return self._device(self._state(), self._id)

  def _rename(self):
    device = self._record()
    if device is None:
      return
    from openpilot.selfdrive.ui.mici.widgets.dialog import BigInputDialog
    device_id = self._id
    def save(value):
      if self._client is not None:
        self._client.set_device_label(device_id, value)
    gui_app.push_widget(BigInputDialog(
      "1-24 letters, digits, spaces, . _ -", default_text=device["label"],
      text_validator=lambda v: (1 <= len(v) <= 24 and v.isascii() and v.strip() == v
                                and all(c.isalnum() or c in " ._-" for c in v)),
      confirm_callback=save))

  def _cabin_toggle(self, _checked):
    device = self._record()
    if device is None or self._client is None or self._client.busy:
      return
    scope, revision, device_id = device["scope"], device["policy_revision"], self._id
    if scope == "driver":
      self._client.set_device_scope(device_id, scope, revision, "road")
    elif scope == "road":
      self._client.set_device_scope(device_id, scope, revision, "driver")

  def _revoke(self):
    device = self._record()
    if device is None:
      return
    if self._client is not None:
      gui_app.push_widget(ForgetDeviceDialog(self._client, self._id, self._devices_page))

  def _update_state(self):
    super()._update_state()
    device = self._record()
    update_value(self._name, device["label"] if device else "--")
    active = self._state().get("driver_enabled")
    permitted = bool(device and device["scope"] == "driver")
    self._cabin.set_checked(permitted)
    update_value(self._cabin, "Unavailable" if active is None else "Off" if not permitted
                          else "On" if active else "Paused / RecordFront")
    editable = bool(device and self._client is not None and not self._client.busy)
    self._name.set_enabled(editable)
    self._cabin.set_enabled(editable and type(active) is bool and device["scope"] in ("road", "driver"))
    self._forget.set_enabled(editable)

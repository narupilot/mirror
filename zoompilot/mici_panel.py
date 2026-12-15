"""Optional native MICI controls for the already-running sender."""

from __future__ import annotations

from openpilot.system.ui.widgets.scroller import NavScroller
from openpilot.selfdrive.ui.mici.widgets.button import BigButton, BigToggle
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
      client.close()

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
    self._initial = True
    self._pin = BigButton("pair device", "Unavailable")
    self._pin.set_click_callback(self._pair)
    self._scroller.add_widget(self._pin)

  def _pair(self):
    state = self._state()
    if self._client is None or self._client.busy or not state:
      return
    if state.get("pairing_active"):
      self._client.revoke_pairing()
    elif state.get("interface") and state.get("bind_address"):
      self._client.issue_pairing()

  def _update_state(self):
    super()._update_state()
    state = self._state()
    active = state.get("pairing_active") is True
    code = self._client.pair_code if self._client is not None else None
    if self._initial and state and self._client is not None and not self._client.busy:
      self._initial = False
      if not active and state.get("interface") and state.get("bind_address"):
        self._client.issue_pairing()
    if active and code and self._client is not None:
      value = f"{code} / {self._client.pair_expires_seconds}s / cancel"
    elif active:
      value = "Active / cancel"
    elif state.get("interface") and state.get("bind_address"):
      value = "Generate one-time PIN"
    else:
      value = "LAN unavailable"
    update_value(self._pin, value)
    self._pin.set_enabled(bool(state and self._client is not None and not self._client.busy
                               and (active or (state.get("interface") and state.get("bind_address")))))


class DevicesPage(MirrorPage):
  def __init__(self):
    super().__init__()
    self._shown = None
    self._rows = [BigButton("", "") for _ in range(16)]
    for row in self._rows:
      row.set_visible(False)
    self._scroller.add_widgets(self._rows)

  def _update_state(self):
    super()._update_state()
    state = self._state()
    devices = state.get("devices", [])
    shown = (state.get("driver_enabled"), tuple((d["id"], d["label"], d["scope"]) for d in devices))
    if self._shown == shown:
      return
    self._shown = shown
    for index, row in enumerate(self._rows):
      row.set_visible(index < len(devices))
      if index < len(devices):
        device = devices[index]
        row.set_text(device["label"])
        row.set_value("Cabin cam on" if device["scope"] == "driver" and state.get("driver_enabled") is True
                      else "Viewing only")
        row.set_click_callback(lambda device_id=device["id"]: self.open_page(DevicePage, device_id))


class DevicePage(MirrorPage):
  def __init__(self, device_id):
    super().__init__()
    self._id = device_id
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
    active = self._state().get("driver_enabled")
    if scope == "driver" and active is True:
      self._client.set_device_scope(device_id, scope, revision, "road")
    elif scope == "road" or (scope == "driver" and active is False):
      from openpilot.selfdrive.ui.mici.widgets.dialog import BigConfirmationDialog
      def grant():
        if self._client is not None:
          self._client.set_device_scope(device_id, scope, revision, "driver")
      icon = gui_app.texture("icons_mici/setup/green_info.png", 64, 64)
      gui_app.push_widget(BigConfirmationDialog(f"Share cabin video\nwith {device['label']}?", icon,
                                                confirm_callback=grant))

  def _revoke(self):
    device = self._record()
    if device is None:
      return
    from openpilot.selfdrive.ui.mici.widgets.dialog import BigConfirmationDialog
    device_id = self._id
    def forget():
      if self._client is not None:
        self._client.revoke_device(device_id)
    icon = gui_app.texture("icons_mici/setup/green_info.png", 64, 64)
    gui_app.push_widget(BigConfirmationDialog(f"Forget {device['label']}?", icon, confirm_callback=forget))

  def _update_state(self):
    super()._update_state()
    device = self._record()
    update_value(self._name, device["label"] if device else "--")
    active = self._state().get("driver_enabled")
    sharing = bool(device and device["scope"] == "driver" and active is True)
    self._cabin.set_checked(sharing)
    update_value(self._cabin, "On" if sharing else "Approval needed" if device and device["scope"] == "driver"
                          and active is False else "Off" if active is not None else "Unavailable")
    editable = bool(device and self._client is not None and not self._client.busy)
    self._name.set_enabled(editable)
    self._cabin.set_enabled(editable and type(active) is bool and device["scope"] in ("road", "driver"))
    self._forget.set_enabled(editable)

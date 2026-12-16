package main

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	webrtcmirror "github.com/dltkddnr04/5w-comma-mirror/webrtc"
)

func TestManagedControlAndLocalEndpoints(t *testing.T) {
	broker := webrtcmirror.NewBroker()
	server := webrtcmirror.NewServer(broker)
	defer server.Close()
	state := &readinessState{managed: true}
	admission := newMediaAdmission(server, state, false, "")
	admission.driver = server
	handler := integrationHandler(server, broker, state, true)

	request := func(method, path string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, nil)
		r.RemoteAddr = "127.0.0.1:8000"
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, r)
		return w
	}
	if got := request("POST", "/v1/offer").Code; got != 404 {
		t.Fatalf("managed loopback accepted a viewer route: HTTP %d", got)
	}
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	registry, err := webrtcmirror.OpenDeviceRegistry(filepath.Join(dir, "devices.json"))
	if err != nil {
		t.Fatal(err)
	}
	admission.devices = registry
	param := filepath.Join(dir, "RecordFront")
	server.BindDriverPolicy(func() bool { return recordFront(param) })
	setParam := func(value string) {
		t.Helper()
		if err := os.WriteFile(param, []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
	}
	for _, invalid := range []string{"0", "", "1\n", "true", "11"} {
		setParam(invalid)
		if recordFront(param) {
			t.Fatal("noncanonical RecordFront allowed")
		}
	}
	setParam("1")

	first, _, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	second, _, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	if err := admission.SetDeviceScope(first.ID, "road", 0, "driver"); err == nil {
		t.Fatal("driver consent was available before media admission")
	}
	if err := admission.SetEnabled(true); err != nil {
		t.Fatal(err)
	}
	if err := admission.SetDeviceScope(first.ID, "road", 0, "driver"); err == nil {
		t.Fatal("driver consent was available without LAN")
	}
	state.setLANBinding("wlan0", "192.168.25.43:8769")
	if err := admission.SetDeviceScope(first.ID, "road", 0, "driver"); err != nil {
		t.Fatal(err)
	}
	if err := admission.SetDeviceScope(second.ID, "road", 0, "driver"); err != nil {
		t.Fatal(err)
	}
	var active struct {
		DriverGrant *webrtcmirror.DriverGrant `json:"driver_grant"`
	}
	demand := request("GET", "/local/v1/demand")
	if err := json.Unmarshal(demand.Body.Bytes(), &active); err != nil || active.DriverGrant == nil || !*admission.Status().DriverEnabled {
		t.Fatalf("local consent was not reflected in demand: %v", err)
	}
	old := active.DriverGrant
	setParam("0")
	if _, current := server.CaptureDemandSnapshot(); current != nil || *admission.Status().DriverEnabled {
		t.Fatal("RecordFront off did not immediately block capture")
	}
	server.RefreshDriverPolicy()
	if err := admission.RevokeDevice(first.ID); err != nil {
		t.Fatal(err)
	}
	if _, ok := server.CurrentDriverGrant(); !ok {
		t.Fatal("revoking one device closed another's grant")
	}
	setParam("1")
	server.RefreshDriverPolicy()
	if _, current := server.CaptureDemandSnapshot(); current == nil || current.Epoch == old.Epoch || !*admission.Status().DriverEnabled {
		t.Fatal("resume must use fresh epoch for remaining viewer")
	}
	if err := os.Remove(param); err != nil {
		t.Fatal(err)
	}
	server.RefreshDriverPolicy()
	if *admission.Status().DriverEnabled {
		t.Fatal("missing RecordFront did not disable sharing")
	}
	if err := admission.SetDeviceScope(second.ID, "driver", 1, "road"); err != nil {
		t.Fatal(err)
	}
	if _, ok := server.CurrentDriverGrant(); ok {
		t.Fatal("last driver permission did not close the grant")
	}
	setParam("1")
	server.RefreshDriverPolicy()
	if *admission.Status().DriverEnabled {
		t.Fatal("global change restored withdrawn permission")
	}
	if err := admission.SetDeviceScope(second.ID, "road", 2, "driver"); err != nil {
		t.Fatal(err)
	}
	if err := admission.SetEnabled(false); err != nil {
		t.Fatal(err)
	}
	if _, ok := server.CurrentDriverGrant(); ok || *admission.Status().DriverEnabled {
		t.Fatal("media disable left driver consent active")
	}
	if devices := registry.List(); len(devices) != 1 || devices[0].Scope != "driver" {
		t.Fatalf("media disable discarded the persistent owner grant: %+v", devices)
	}
	if err := admission.SetEnabled(true); err != nil {
		t.Fatal(err)
	}
	if _, ok := server.CurrentDriverGrant(); !ok || !*admission.Status().DriverEnabled {
		t.Fatal("re-enabling media did not restore the persisted grant")
	}
}

func TestLocalDriverControlSchema(t *testing.T) {
	for _, tc := range []struct {
		body string
		ok   bool
	}{
		{`{"schema":2,"action":"set_driver_enabled","enabled":true}`, false},
		{`{"schema":2,"action":"set_driver_enabled"}`, false},
		{`{"schema":2,"action":"set_driver_enabled","enabled":true,"target":"browser"}`, false},
		{`{"schema":2,"action":"set_driver_enabled","enabled":true,"device_id":"viewer"}`, false},
	} {
		_, err := readMICIRequest(strings.NewReader(tc.body + "\n"))
		if (err == nil) != tc.ok {
			t.Errorf("unexpected result for %s: %v", tc.body, err)
		}
	}
}

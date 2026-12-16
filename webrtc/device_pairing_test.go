package webrtcmirror

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func newTestDeviceRegistry(t *testing.T) *DeviceRegistry {
	t.Helper()
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	registry, err := OpenDeviceRegistry(filepath.Join(dir, "mici.devices"))
	if err != nil {
		t.Fatal(err)
	}
	return registry
}

func TestPairingIssuesSingleUseShortLivedPINAndHashOnlyCredential(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	manager := NewPairingManager()
	code, ttl, err := manager.Issue()
	if err != nil || !validPIN(code) || ttl != 120 {
		t.Fatalf("issue code: %q %d %v", code, ttl, err)
	}
	peer := netip.MustParseAddr("192.168.1.24")
	if _, _, err := manager.Pair("not-a-pin", peer, registry); err == nil {
		t.Fatal("wrong PIN accepted")
	}
	device, credential, err := manager.Pair(code, peer, registry)
	if err != nil {
		t.Fatal(err)
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(credential)
	if err != nil || len(decoded) != 32 || !validDeviceID(device.ID) {
		t.Fatal("invalid enrolled credential or device id")
	}
	if _, _, err := manager.Pair(code, peer, registry); err == nil {
		t.Fatal("PIN was reusable")
	}
	if id, ok := registry.Authenticate(credential); !ok || id != device.ID {
		t.Fatal("new credential did not authenticate")
	}
	data, err := os.ReadFile(registry.path)
	if err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256(decoded)
	if strings.Contains(string(data), credential) || !strings.Contains(string(data), hex.EncodeToString(digest[:])) {
		t.Fatal("registry must persist only the credential hash")
	}
	mode, err := os.Stat(registry.path)
	if err != nil || mode.Mode().Perm() != 0600 {
		t.Fatal("registry file mode is not 0600")
	}
	reloaded, err := OpenDeviceRegistry(registry.path)
	if err != nil {
		t.Fatal(err)
	}
	if id, ok := reloaded.Authenticate(credential); !ok || id != device.ID {
		t.Fatal("credential did not survive a reload")
	}
}

func TestPairingBoundsGlobalFailuresCancellationAndExpiry(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	manager := NewPairingManager()
	code, _, err := manager.Issue()
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < maxPinTries; i++ {
		wrong := "9999"
		if code == wrong {
			wrong = "0000"
		}
		peer := netip.AddrFrom4([4]byte{192, 168, 1, byte(i + 1)})
		if _, _, err := manager.Pair(wrong, peer, registry); !errors.Is(err, ErrPairingRejected) {
			t.Fatalf("failure %d: %v", i, err)
		}
	}
	peer := netip.MustParseAddr("192.168.1.20")
	if manager.Active() {
		t.Fatal("exhausted PIN still active")
	}
	if _, _, err := manager.Pair(code, peer, registry); !errors.Is(err, ErrPairingUnavailable) {
		t.Fatal("global failure limit not enforced")
	}
	code, _, err = manager.Issue()
	if err != nil {
		t.Fatal(err)
	}
	manager.Revoke()
	if _, _, err := manager.Pair(code, peer, registry); !errors.Is(err, ErrPairingUnavailable) {
		t.Fatal("cancelled PIN accepted")
	}
	code, _, err = manager.Issue()
	if err != nil {
		t.Fatal(err)
	}
	manager.clock = func() time.Time { return time.Now().Add(pinLifetime + time.Second) }
	if _, _, err := manager.Pair(code, peer, registry); !errors.Is(err, ErrPairingUnavailable) {
		t.Fatal("expired PIN accepted")
	}
}

func TestPairingIndependentCredentialsAndLeadingZeroPIN(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	manager := NewPairingManager()
	peer := netip.MustParseAddr("192.168.25.43")
	// Inject a valid leading-zero lease, without relying on a random draw.
	manager.code = &pinLease{code: "0123", expires: time.Now().Add(pinLifetime)}
	first, firstToken, err := manager.Pair("0123", peer, registry)
	if err != nil || first.Scope != "road" {
		t.Fatalf("pair failed: %v", err)
	}
	if _, _, err := manager.Pair("0123", peer, registry); !errors.Is(err, ErrPairingUnavailable) {
		t.Fatal("consumed PIN accepted")
	}
	code, _, err := manager.Issue()
	if err != nil {
		t.Fatal(err)
	}
	second, secondToken, err := manager.Pair(code, peer, registry)
	if err != nil || first.ID == second.ID || firstToken == secondToken {
		t.Fatal("identities not independent")
	}
	if revoked, err := registry.Revoke(first.ID); err != nil || !revoked {
		t.Fatal("revoke failed")
	}
	if _, ok := registry.Authenticate(firstToken); ok {
		t.Fatal("revoked token accepted")
	}
	if id, ok := registry.Authenticate(secondToken); !ok || id != second.ID {
		t.Fatal("unrelated identity revoked")
	}
}

func TestOwnerGrantedDriverScopeSurvivesSenderRestart(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	device, token, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	if err := registry.CompareAndSetScope(device.ID, "road", 0, "driver"); err != nil {
		t.Fatal(err)
	}
	reloaded, err := OpenDeviceRegistry(registry.path)
	if err != nil {
		t.Fatal(err)
	}
	if id, ok := reloaded.Authenticate(token); !ok || id != device.ID {
		t.Fatal("restart lost identity")
	}
	if !reloaded.AllowsFeeds(device.ID, []string{"driver"}) || !reloaded.AllowsFeeds(device.ID, []string{"ui", "wide"}) {
		t.Fatal("restart lost an explicitly persisted owner grant")
	}
	if got := reloaded.List(); len(got) != 1 || got[0].Scope != "driver" || got[0].PolicyRevision != 1 {
		t.Fatalf("restart did not expose persisted scope: %+v", got)
	}
}

func TestLegacyOneShotDriverScopeStillExpiresOnRestart(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "devices.json")
	legacy := []byte("{\"schema\":1,\"devices\":[{\"id\":\"AAAAAAAAAAAAAAAAAAAAAA\",\"sha256\":\"" + strings.Repeat("0", 64) + "\",\"created_at\":1,\"scope\":\"driver\",\"policy_revision\":1}]}\n")
	if err := os.WriteFile(path, legacy, 0600); err != nil {
		t.Fatal(err)
	}
	registry, err := OpenDeviceRegistry(path)
	if err != nil {
		t.Fatal(err)
	}
	got := registry.List()
	if len(got) != 1 || got[0].Scope != "road" || got[0].PolicyRevision != 2 || registry.AllowsFeeds(got[0].ID, []string{"driver"}) {
		t.Fatalf("legacy one-shot driver grant was revived: %+v", got)
	}
}

func TestDeviceRevokeFencesAuthenticationAndRejectsUnsafeRegistry(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	device, credential, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	var writes int
	active, err := registry.WithActive(device.ID, func() error { writes++; return nil })
	if err != nil || !active || writes != 1 {
		t.Fatal("active device send boundary failed")
	}
	revoked, err := registry.Revoke(device.ID)
	if err != nil || !revoked {
		t.Fatal("device revoke failed")
	}
	if _, ok := registry.Authenticate(credential); ok {
		t.Fatal("revoked credential still authenticates")
	}
	active, err = registry.WithActive(device.ID, func() error { writes++; return nil })
	if active || err == nil || writes != 1 {
		t.Fatal("revoked device crossed send boundary")
	}
	if again, err := registry.Revoke(device.ID); err != nil || again {
		t.Fatal("revoke should be idempotent")
	}

	path := filepath.Join(filepath.Dir(registry.path), "unsafe.json")
	if err := os.WriteFile(path, []byte(`{"schema":1,"devices":[]}`), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := OpenDeviceRegistry(path); err == nil {
		t.Fatal("unsafe registry permissions accepted")
	}
}

func TestDeviceSendLockIsPerViewerAndRevokeDrainsOnlyTargetViewer(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	first, _, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	second, _, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	entered, release := make(chan struct{}), make(chan struct{})
	writeDone := make(chan error, 1)
	go func() {
		_, writeErr := registry.WithActive(first.ID, func() error {
			close(entered)
			<-release
			return nil
		})
		writeDone <- writeErr
	}()
	<-entered
	otherDone := make(chan error, 1)
	go func() {
		active, writeErr := registry.WithActive(second.ID, func() error { return nil })
		if !active && writeErr == nil {
			writeErr = errors.New("unrelated viewer was denied")
		}
		otherDone <- writeErr
	}()
	select {
	case err := <-otherDone:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("one viewer's send blocked another viewer")
	}
	revokeDone := make(chan error, 1)
	go func() {
		revoked, revokeErr := registry.Revoke(first.ID)
		if revokeErr == nil && !revoked {
			revokeErr = errors.New("target viewer was not revoked")
		}
		revokeDone <- revokeErr
	}()
	select {
	case err := <-revokeDone:
		t.Fatalf("revoke returned during an in-flight target send: %v", err)
	case <-time.After(25 * time.Millisecond):
	}
	close(release)
	if err := <-writeDone; err != nil {
		t.Fatal(err)
	}
	if err := <-revokeDone; err != nil {
		t.Fatal(err)
	}
	if active, err := registry.WithActive(first.ID, func() error { return nil }); active || err == nil {
		t.Fatal("revoked viewer crossed the send boundary")
	}
	if active, err := registry.WithActive(second.ID, func() error { return nil }); !active || err != nil {
		t.Fatal("revocation affected an unrelated viewer")
	}
}

func TestDeviceFeedSendsAreConcurrentAndRevokeFencesThem(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	device, _, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	if err := registry.CompareAndSetScope(device.ID, "road", 0, "road"); err != nil {
		t.Fatal(err)
	}

	wideEntered := make(chan struct{})
	releaseWide := make(chan struct{})
	wideDone := make(chan error, 1)
	go func() {
		active, writeErr := registry.WithActiveFeed(device.ID, "wide", func() error {
			close(wideEntered)
			<-releaseWide
			return nil
		})
		if !active && writeErr == nil {
			writeErr = errors.New("Wide feed was denied")
		}
		wideDone <- writeErr
	}()
	<-wideEntered

	// A blocked Wide track must not serialize the other tracks belonging to
	// the same paired receiver. The road scope is explicit and still excludes
	// the synthetic Driver path.
	for _, feed := range []string{"ui", "narrow"} {
		feed := feed
		done := make(chan error, 1)
		go func() {
			active, writeErr := registry.WithActiveFeed(device.ID, feed, func() error { return nil })
			if !active && writeErr == nil {
				writeErr = errors.New("feed was denied")
			}
			done <- writeErr
		}()
		select {
		case err := <-done:
			if err != nil {
				t.Fatalf("%s send failed: %v", feed, err)
			}
		case <-time.After(time.Second):
			t.Fatalf("slow Wide send blocked independent %s track", feed)
		}
	}
	if active, err := registry.WithActiveFeed(device.ID, "driver", func() error { return nil }); active || err == nil {
		t.Fatal("road permission admitted the synthetic Driver feed")
	}

	revokeDone := make(chan error, 1)
	go func() {
		revoked, revokeErr := registry.Revoke(device.ID)
		if revokeErr == nil && !revoked {
			revokeErr = errors.New("target device was not revoked")
		}
		revokeDone <- revokeErr
	}()
	select {
	case err := <-revokeDone:
		t.Fatalf("revoke crossed an in-flight Wide send: %v", err)
	case <-time.After(25 * time.Millisecond):
	}
	close(releaseWide)
	if err := <-wideDone; err != nil {
		t.Fatal(err)
	}
	if err := <-revokeDone; err != nil {
		t.Fatal(err)
	}
	for _, feed := range []string{"ui", "wide", "narrow"} {
		if active, err := registry.WithActiveFeed(device.ID, feed, func() error { return nil }); active || err == nil {
			t.Fatalf("revoked %s feed crossed the send boundary", feed)
		}
	}
}

func TestDevicePolicyDefaultsToRoadAndOwnerCanTightenWithoutAffectingOtherViewer(t *testing.T) {
	registry := newTestDeviceRegistry(t)
	first, _, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	second, _, err := registry.Pair()
	if err != nil {
		t.Fatal(err)
	}
	if first.Scope != "road" || first.Label != "Viewer" || second.Label != "Viewer 2" {
		t.Fatalf("unsafe or surprising new-device defaults: %+v", first)
	}
	if !registry.AllowsFeeds(first.ID, []string{"ui", "wide", "narrow"}) {
		t.Fatal("new viewer lacks road-feed permission")
	}
	if !registry.AllowsFeeds(first.ID, []string{"ui"}) {
		t.Fatal("UI scope denied the UI feed")
	}
	if err := registry.CompareAndSetScope(first.ID, "road", 0, "driver"); err != nil {
		t.Fatal(err)
	}
	if !registry.AllowsFeeds(first.ID, []string{"ui", "wide", "narrow"}) {
		t.Fatal("owner driver scope did not retain road")
	}
	if !registry.AllowsFeeds(first.ID, []string{"ui", "driver"}) {
		t.Fatal("owner driver scope not applied")
	}
	if err := registry.SetLabel(first.ID, "Head Unit"); err != nil {
		t.Fatal(err)
	}
	if err := registry.CompareAndSetScope(first.ID, "driver", 2, "ui"); err != nil {
		t.Fatal(err)
	}
	if err := registry.CompareAndSetScope(first.ID, "road", 2, "road"); err == nil {
		t.Fatal("stale scope update unexpectedly succeeded after the scope changed")
	}
	if err := registry.CompareAndSetScope(first.ID, "road", 0, "driver"); err == nil {
		t.Fatal("ABA stale grant confirmation unexpectedly succeeded")
	}
	if registry.AllowsFeeds(first.ID, []string{"ui", "wide"}) {
		t.Fatal("tightened viewer scope still allows road feed")
	}
	if active, err := registry.WithActiveFeed(first.ID, "wide", func() error { return nil }); active || err == nil {
		t.Fatal("tightened scope crossed the active send boundary")
	}
	if !registry.AllowsFeeds(second.ID, []string{"ui", "wide"}) {
		t.Fatal("policy change affected unrelated viewer")
	}
	if err := registry.SetLabel(first.ID, "bad\nlabel"); err == nil {
		t.Fatal("control character label accepted")
	}
	if err := registry.CompareAndSetScope(first.ID, "ui", 3, "invalid"); err == nil {
		t.Fatal("unsupported scope accepted")
	}
	listed := registry.List()
	found := false
	for _, item := range listed {
		if item.ID == first.ID {
			found = item.Label == "Head Unit" && item.Scope == "ui" && item.PolicyRevision == 3
		}
	}
	if !found {
		t.Fatalf("updated owner policy not visible: %+v", listed)
	}
}

func TestLegacyRegistryWithoutPolicyRetainsEffectivePermissionsWithoutRewrite(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "devices.json")
	legacy := []byte("{\"schema\":1,\"devices\":[{\"id\":\"AAAAAAAAAAAAAAAAAAAAAA\",\"sha256\":\"" + strings.Repeat("0", 64) + "\",\"created_at\":1}]}\n")
	if err := os.WriteFile(path, legacy, 0600); err != nil {
		t.Fatal(err)
	}
	registry, err := OpenDeviceRegistry(path)
	if err != nil {
		t.Fatal(err)
	}
	listed := registry.List()
	if len(listed) != 1 || listed[0].Scope != "road" || listed[0].Label != "Viewer" {
		t.Fatalf("legacy registration behavior changed: %+v", listed)
	}
	if !registry.AllowsFeeds(listed[0].ID, []string{"ui", "wide", "narrow"}) {
		t.Fatal("legacy registration was silently tightened without migration")
	}
	after, err := os.ReadFile(path)
	if err != nil || string(after) != string(legacy) {
		t.Fatal("opening legacy policy rewrote registry")
	}
}

package webrtcmirror

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	maxPairedDevices = 16
	maxPinPeerTries  = 5
	maxPinTries      = 5
	pinLifetime      = 120 * time.Second
	maxRegistryBytes = 16 * 1024
)

// A receiver class is a pairing preference, never proof of device identity.
const (
	browserType = "browser"
	gen5WType   = "gen5w"
)

type pairedDevice struct {
	ID         string `json:"id"`
	Hash       string `json:"sha256"`
	CreatedAt  int64  `json:"created_at"`
	Label      string `json:"label,omitempty"`
	Scope      string `json:"scope,omitempty"`
	Revision   uint64 `json:"policy_revision,omitempty"`
	ClientType string `json:"client_type,omitempty"`
	Persistent bool   `json:"persistent_consent,omitempty"`
}

type deviceRegistryDocument struct {
	Schema  int            `json:"schema"`
	Devices []pairedDevice `json:"devices"`
}

type DeviceInfo struct {
	ID             string `json:"id"`
	CreatedAt      int64  `json:"created_at"`
	Label          string `json:"label"`
	Scope          string `json:"scope"`
	PolicyRevision uint64 `json:"policy_revision"`
}

// DeviceRegistry stores only SHA-256 hashes of random 256-bit bearer secrets.
// Its parent must be an already-existing service-private directory.
type DeviceRegistry struct {
	mu      sync.Mutex
	path    string
	devices map[string]pairedDevice
	auth    map[string]*deviceAuthorization
}

type deviceAuthorization struct {
	// Sends on separate feed tracks for one paired viewer are independent.
	// A read lock preserves the revoke/scope-change fence while allowing those
	// writes to proceed concurrently; a Mutex here serialized every track.
	mu     sync.RWMutex
	active bool
	scope  string
}

func OpenDeviceRegistry(path string) (*DeviceRegistry, error) {
	if !filepath.IsAbs(path) || len(path) > 200 {
		return nil, errors.New("invalid device registry path")
	}
	parent, err := os.Lstat(filepath.Dir(path))
	if err != nil || !parent.IsDir() || parent.Mode()&os.ModeSymlink != 0 ||
		parent.Mode().Perm()&0077 != 0 || !ownedByCurrentUser(parent) {
		return nil, errors.New("device registry directory is not owner-private")
	}
	r := &DeviceRegistry{path: path, devices: make(map[string]pairedDevice), auth: make(map[string]*deviceAuthorization)}
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return r, nil
	}
	if err != nil || !info.Mode().IsRegular() || info.Mode()&os.ModeSymlink != 0 ||
		info.Mode().Perm() != 0600 || !ownedByCurrentUser(info) {
		return nil, errors.New("device registry file is unsafe")
	}
	file, err := os.Open(path)
	if err != nil {
		return nil, errors.New("device registry could not be opened")
	}
	defer file.Close()
	opened, err := file.Stat()
	if err != nil || !os.SameFile(info, opened) || opened.Size() > maxRegistryBytes {
		return nil, errors.New("device registry file is unsafe")
	}
	data, err := io.ReadAll(io.LimitReader(file, maxRegistryBytes+1))
	if err != nil || len(data) > maxRegistryBytes || len(data) == 0 || data[len(data)-1] != '\n' {
		return nil, errors.New("device registry file is invalid")
	}
	var document deviceRegistryDocument
	decoder := json.NewDecoder(strings.NewReader(string(data)))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&document) != nil || document.Schema != 1 || len(document.Devices) > maxPairedDevices {
		return nil, errors.New("device registry schema is invalid")
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		return nil, errors.New("device registry has trailing data")
	}
	canonical, _ := json.Marshal(document)
	canonical = append(canonical, '\n')
	if subtle.ConstantTimeCompare(canonical, data) != 1 {
		return nil, errors.New("device registry encoding is not canonical")
	}
	reservedLabels := make(map[string]struct{}, len(document.Devices))
	for _, device := range document.Devices {
		if device.Label != "" {
			reservedLabels[device.Label] = struct{}{}
		}
	}
	for _, device := range document.Devices {
		if !validDeviceID(device.ID) || !validDigestHex(device.Hash) || device.CreatedAt <= 0 {
			return nil, errors.New("device registry entry is invalid")
		}
		if _, exists := r.devices[device.ID]; exists {
			return nil, errors.New("device registry contains duplicate ids")
		}
		if device.Label != "" && !validDeviceLabel(device.Label) {
			return nil, errors.New("device registry label is invalid")
		}
		if device.Scope != "" && !validDeviceScope(device.Scope) {
			return nil, errors.New("device registry scope is invalid")
		}
		if device.ClientType != "" && !validClientType(device.ClientType) {
			return nil, errors.New("device registry client type is invalid")
		}
		if device.Label == "" {
			base := "Viewer"
			if device.ClientType == gen5WType {
				base = "Gen5W"
			}
			device.Label = uniqueLabelInSet(reservedLabels, base)
			reservedLabels[device.Label] = struct{}{}
		}
		// Older driver grants were one-shot. Only grants explicitly saved by the
		// MICI owner flow survive a sender restart.
		if device.Scope == "driver" && !device.Persistent {
			if device.Revision == ^uint64(0) {
				return nil, errors.New("device policy revision exhausted")
			}
			device.Scope = "road"
			device.Revision++
		}
		r.devices[device.ID] = device
		r.auth[device.ID] = &deviceAuthorization{active: true, scope: effectiveDeviceScope(device.Scope)}
	}
	return r, nil
}

func ownedByCurrentUser(info os.FileInfo) bool {
	stat, ok := info.Sys().(*syscall.Stat_t)
	return ok && int(stat.Uid) == os.Geteuid()
}

func validDeviceID(id string) bool {
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(id)
	return err == nil && len(decoded) == 16 && base64.RawURLEncoding.EncodeToString(decoded) == id
}

func validDigestHex(value string) bool {
	decoded, err := hex.DecodeString(value)
	return err == nil && len(decoded) == sha256.Size && hex.EncodeToString(decoded) == value
}

// Device labels are intentionally small and plain: MICI renders them as text,
// while restricted characters keep terminal/control escapes out of diagnostics.
func validDeviceLabel(value string) bool {
	if len(value) < 1 || len(value) > 24 || strings.TrimSpace(value) != value {
		return false
	}
	for _, r := range value {
		if !(r >= 'A' && r <= 'Z' || r >= 'a' && r <= 'z' || r >= '0' && r <= '9' ||
			r == ' ' || r == '-' || r == '_' || r == '.') {
			return false
		}
	}
	return true
}

func validDeviceScope(scope string) bool {
	return scope == "ui" || scope == "road" || scope == "driver"
}

func validClientType(target string) bool {
	return target == browserType || target == gen5WType
}

// Registrations created before per-device scopes could receive road views.
// Preserve their effective permission without rewriting the registry.
func effectiveDeviceScope(scope string) string {
	if scope == "" {
		return "road"
	}
	return scope
}

func deviceInfo(device pairedDevice) DeviceInfo {
	return DeviceInfo{ID: device.ID, CreatedAt: device.CreatedAt, Label: device.Label,
		Scope: effectiveDeviceScope(device.Scope), PolicyRevision: device.Revision}
}

func (r *DeviceRegistry) persistLocked(next map[string]pairedDevice) error {
	devices := make([]pairedDevice, 0, len(next))
	for _, device := range next {
		devices = append(devices, device)
	}
	sort.Slice(devices, func(i, j int) bool { return devices[i].ID < devices[j].ID })
	data, err := json.Marshal(deviceRegistryDocument{Schema: 1, Devices: devices})
	if err != nil || len(data)+1 > maxRegistryBytes {
		return errors.New("device registry exceeds its limit")
	}
	data = append(data, '\n')
	dir := filepath.Dir(r.path)
	tmp, err := os.CreateTemp(dir, ".devices-*")
	if err != nil {
		return errors.New("device registry temporary file could not be created")
	}
	tmpPath := tmp.Name()
	defer os.Remove(tmpPath)
	if err := tmp.Chmod(0600); err != nil {
		_ = tmp.Close()
		return errors.New("device registry temporary file could not be secured")
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return errors.New("device registry could not be written")
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return errors.New("device registry could not be synced")
	}
	if err := tmp.Close(); err != nil {
		return errors.New("device registry could not be closed")
	}
	if err := os.Rename(tmpPath, r.path); err != nil {
		return errors.New("device registry could not be installed")
	}
	directory, err := os.Open(dir)
	if err != nil {
		return errors.New("device registry directory could not be synced")
	}
	defer directory.Close()
	if err := directory.Sync(); err != nil {
		return errors.New("device registry directory could not be synced")
	}
	r.devices = next
	return nil
}

func (r *DeviceRegistry) Pair() (DeviceInfo, string, error) {
	return r.pairIdentified("Viewer", browserType, false)
}

// pairIdentified persists a non-authoritative receiver class and a unique
// default display label. A caller may request the initial Gen5W cabin grant
// only after validating its own pairing and managed-policy gates.
func (r *DeviceRegistry) pairIdentified(label, clientType string, defaultGen5WDriver bool) (DeviceInfo, string, error) {
	if !validDeviceLabel(label) || !validClientType(clientType) {
		return DeviceInfo{}, "", errors.New("invalid paired receiver identity")
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.devices) >= maxPairedDevices {
		return DeviceInfo{}, "", errors.New("device registry is full")
	}
	secret := make([]byte, 32)
	if _, err := rand.Read(secret); err != nil {
		return DeviceInfo{}, "", errors.New("device credential generation failed")
	}
	idBytes := make([]byte, 16)
	if _, err := rand.Read(idBytes); err != nil {
		return DeviceInfo{}, "", errors.New("device id generation failed")
	}
	id := base64.RawURLEncoding.EncodeToString(idBytes)
	digest := sha256.Sum256(secret)
	scope := "road"
	if clientType == gen5WType && defaultGen5WDriver {
		scope = "driver"
	}
	label = uniqueDeviceLabel(r.devices, label)
	device := pairedDevice{ID: id, Hash: hex.EncodeToString(digest[:]), CreatedAt: time.Now().Unix(),
		Label: label, Scope: scope, ClientType: clientType,
		Persistent: clientType == gen5WType && scope == "driver"}
	next := make(map[string]pairedDevice, len(r.devices)+1)
	for key, value := range r.devices {
		next[key] = value
	}
	next[id] = device
	if err := r.persistLocked(next); err != nil {
		return DeviceInfo{}, "", err
	}
	r.auth[id] = &deviceAuthorization{active: true, scope: scope}
	return deviceInfo(device), base64.RawURLEncoding.EncodeToString(secret), nil
}

func uniqueDeviceLabel(devices map[string]pairedDevice, base string) string {
	used := make(map[string]struct{}, len(devices))
	for _, device := range devices {
		used[device.Label] = struct{}{}
	}
	return uniqueLabelInSet(used, base)
}

func uniqueLabelInSet(used map[string]struct{}, base string) string {
	if _, exists := used[base]; !exists {
		return base
	}
	for n := 2; n <= maxPairedDevices+1; n++ {
		candidate := fmt.Sprintf("%s %d", base, n)
		if _, exists := used[candidate]; !exists {
			return candidate
		}
	}
	return "Viewer"
}

func (r *DeviceRegistry) Authenticate(token string) (string, bool) {
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(token)
	if err != nil || len(decoded) != sha256.Size || base64.RawURLEncoding.EncodeToString(decoded) != token {
		return "", false
	}
	digest := sha256.Sum256(decoded)
	encoded := hex.EncodeToString(digest[:])
	r.mu.Lock()
	defer r.mu.Unlock()
	for id, device := range r.devices {
		if subtle.ConstantTimeCompare([]byte(encoded), []byte(device.Hash)) == 1 {
			return id, true
		}
	}
	return "", false
}

func (r *DeviceRegistry) Has(id string) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	_, exists := r.devices[id]
	return exists
}

// WithActive serializes only this device's media-send boundary with revoke.
// Unrelated viewers never wait on a global registry lock during RTP writes.
func (r *DeviceRegistry) WithActive(id string, fn func() error) (bool, error) {
	return r.WithActiveFeed(id, "ui", fn)
}

// WithActiveFeed rechecks the revocable device policy at the actual send
// boundary. A driver scope still requires an independent active capture grant.
func (r *DeviceRegistry) WithActiveFeed(id, feed string, fn func() error) (bool, error) {
	return r.withActiveFeeds(id, []string{feed}, fn)
}

func (r *DeviceRegistry) withActiveFeeds(id string, feeds []string, fn func() error) (bool, error) {
	r.mu.Lock()
	authorization := r.auth[id]
	_, exists := r.devices[id]
	r.mu.Unlock()
	if !exists || authorization == nil {
		return false, errors.New("device authorization revoked")
	}
	authorization.mu.RLock()
	defer authorization.mu.RUnlock()
	if !authorization.active {
		return false, errors.New("device authorization revoked")
	}
	for _, feed := range feeds {
		if !deviceScopeAllows(authorization.scope, feed) {
			return false, errors.New("device feed permission denied")
		}
	}
	return true, fn()
}

func deviceScopeAllows(scope, feed string) bool {
	switch feed {
	case "ui":
		return true
	case "wide", "narrow":
		return scope == "road" || scope == "driver"
	case "driver":
		return scope == "driver"
	default:
		return false
	}
}

// AllowsFeeds is the offer-admission policy check. Scope can only be changed
// through the owner-local MICI control socket, never through an offer field.
func (r *DeviceRegistry) AllowsFeeds(id string, feeds []string) bool {
	allowed, _ := r.withActiveFeeds(id, feeds, func() error { return nil })
	return allowed
}

func (r *DeviceRegistry) updateOwnerField(id string, update func(*pairedDevice) error) error {
	if !validDeviceID(id) {
		return errors.New("invalid device id")
	}
	r.mu.Lock()
	authorization := r.auth[id]
	device, exists := r.devices[id]
	r.mu.Unlock()
	if !exists || authorization == nil {
		return errors.New("device is not registered")
	}
	authorization.mu.Lock()
	defer authorization.mu.Unlock()
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.auth[id] != authorization || !authorization.active {
		return errors.New("device is not registered")
	}
	device = r.devices[id]
	if err := update(&device); err != nil {
		return err
	}
	if device.Revision == ^uint64(0) {
		return errors.New("device policy revision exhausted")
	}
	device.Revision++
	next := make(map[string]pairedDevice, len(r.devices))
	for key, value := range r.devices {
		next[key] = value
	}
	next[id] = device
	if err := r.persistLocked(next); err != nil {
		return err
	}
	authorization.scope = effectiveDeviceScope(device.Scope)
	return nil
}

// SetLabel changes only the display label, so delayed label dialogs cannot
// restore an old access scope.
func (r *DeviceRegistry) SetLabel(id, label string) error {
	if !validDeviceLabel(label) {
		return errors.New("invalid device label")
	}
	return r.updateOwnerField(id, func(device *pairedDevice) error { device.Label = label; return nil })
}

// CompareAndSetScope applies an owner-selected permission transition only if
// the current effective scope still matches the dialog's observed value.
func (r *DeviceRegistry) CompareAndSetScope(id, expectedScope string, expectedRevision uint64, newScope string) error {
	if !validDeviceScope(expectedScope) || !validDeviceScope(newScope) {
		return errors.New("invalid device scope")
	}
	return r.updateOwnerField(id, func(device *pairedDevice) error {
		current := effectiveDeviceScope(device.Scope)
		if current != expectedScope || device.Revision != expectedRevision {
			return errors.New("device scope changed; refresh MICI state")
		}
		device.Scope = newScope
		device.Persistent = newScope == "driver"
		return nil
	})
}

func (r *DeviceRegistry) List() []DeviceInfo {
	r.mu.Lock()
	defer r.mu.Unlock()
	result := make([]DeviceInfo, 0, len(r.devices))
	for _, device := range r.devices {
		result = append(result, deviceInfo(device))
	}
	sort.Slice(result, func(i, j int) bool { return result[i].ID < result[j].ID })
	return result
}

func (r *DeviceRegistry) Revoke(id string) (bool, error) {
	if !validDeviceID(id) {
		return false, errors.New("invalid device id")
	}
	r.mu.Lock()
	authorization := r.auth[id]
	_, exists := r.devices[id]
	r.mu.Unlock()
	if !exists || authorization == nil {
		return false, nil
	}
	authorization.mu.Lock()
	defer authorization.mu.Unlock()
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.auth[id] != authorization {
		return false, nil
	}
	if _, exists := r.devices[id]; !exists {
		return false, nil
	}
	next := make(map[string]pairedDevice, len(r.devices)-1)
	for key, value := range r.devices {
		if key != id {
			next[key] = value
		}
	}
	if err := r.persistLocked(next); err != nil {
		return false, err
	}
	authorization.active = false
	delete(r.auth, id)
	return true, nil
}

// ErrPairingUnavailable denotes an absent, expired, cancelled or exhausted PIN.
var ErrPairingUnavailable = errors.New("pairing unavailable")
var ErrPairingRejected = errors.New("pairing rejected")

type pinLease struct {
	code     string
	expires  time.Time
	failures int
}

type PairingManager struct {
	mu    sync.Mutex
	code  *pinLease
	clock func() time.Time
}

func NewPairingManager() *PairingManager {
	return &PairingManager{clock: time.Now}
}

func (p *PairingManager) Issue() (string, int, error) {
	n, err := rand.Int(rand.Reader, big.NewInt(10000))
	if err != nil {
		return "", 0, errors.New("pairing code generation failed")
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	code := fmt.Sprintf("%04d", n.Int64())
	p.code = &pinLease{code: code, expires: p.clock().Add(pinLifetime)}
	return code, int(pinLifetime / time.Second), nil
}

func (p *PairingManager) Revoke() {
	p.mu.Lock()
	p.code = nil
	p.mu.Unlock()
}

func (p *PairingManager) Active() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.code != nil && p.clock().Before(p.code.expires) && p.code.failures < maxPinTries
}

func (p *PairingManager) Pair(code string, peer netip.Addr, registry *DeviceRegistry) (DeviceInfo, string, error) {
	return p.pairIdentified(code, peer, registry, "Viewer", browserType, false)
}

func (p *PairingManager) pairIdentified(code string, peer netip.Addr, registry *DeviceRegistry,
	label, clientType string, defaultGen5WDriver bool) (DeviceInfo, string, error) {
	if registry == nil || !peer.IsValid() || !peer.Is4() {
		return DeviceInfo{}, "", ErrPairingRejected
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	lease := p.code
	if lease == nil || !p.clock().Before(lease.expires) || lease.failures >= maxPinTries {
		return DeviceInfo{}, "", ErrPairingUnavailable
	}
	if !validPIN(code) || subtle.ConstantTimeCompare([]byte(code), []byte(lease.code)) != 1 {
		lease.failures++
		if lease.failures >= maxPinTries {
			p.code = nil
		}
		return DeviceInfo{}, "", ErrPairingRejected
	}
	// Consumption and registry creation are serialized with cancellation.
	// A failed write still consumes the PIN.
	p.code = nil
	device, credential, err := registry.pairIdentified(label, clientType, defaultGen5WDriver)
	if err != nil {
		return DeviceInfo{}, "", fmt.Errorf("pairing registry unavailable: %w", err)
	}
	return device, credential, nil
}

func validPIN(value string) bool {
	if len(value) != 4 {
		return false
	}
	for _, char := range value {
		if char < '0' || char > '9' {
			return false
		}
	}
	return true
}

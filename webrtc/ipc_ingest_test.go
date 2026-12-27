package webrtcmirror

import (
	"bytes"
	"encoding/binary"
	"testing"
)

func encodeFixtureEnvelope(kind byte, feed byte, profile byte, clock byte, epoch string, config, payload []byte, timestamp uint64) []byte {
	header := make([]byte, ipcV3HeaderSize)
	copy(header[:4], "CMIP")
	header[4], header[5], header[6], header[7] = 3, 1, feed, kind
	header[8], header[9] = profile, clock
	binary.BigEndian.PutUint64(header[12:20], 44)
	binary.BigEndian.PutUint64(header[20:28], timestamp)
	binary.BigEndian.PutUint32(header[28:32], uint32(len(config)))
	binary.BigEndian.PutUint32(header[32:36], uint32(len(payload)))
	binary.BigEndian.PutUint16(header[36:38], uint16(len(epoch)))
	return bytes.Join([][]byte{header, []byte(epoch), config, payload}, nil)
}

func TestSourceEnvelopeV3PreservesClockEpochAndBrokerBoundary(t *testing.T) {
	config := annexB([]byte{0x67, 0x42, 0xe0, 0x1f}, []byte{0x68, 0xce})
	idr := annexB([]byte{0x65, 0xaa})
	record := encodeFixtureEnvelope(1, 1, 0, 1, "boot-A", config, idr, 987654321)
	envelope, err := ReadSourceEnvelope(bytes.NewReader(record))
	if err != nil {
		t.Fatal(err)
	}
	if envelope.Feed != "wide" || envelope.Epoch != "boot-A" || envelope.Clock != ClockBoottime ||
		envelope.Sequence != 44 || envelope.CapturedNS != 987654321 {
		t.Fatalf("lost source metadata: %+v", envelope)
	}
	broker := NewBroker()
	sub, err := broker.Subscribe("wide", Primary)
	if err != nil {
		t.Fatal(err)
	}
	defer sub.Close()
	if err = broker.PublishEnvelope(envelope); err != nil {
		t.Fatal(err)
	}
	got := <-sub.queue
	if got.SourceEpoch != "boot-A" || got.ClockDomain != string(ClockBoottime) || uint64(got.Timestamp) != 987654321 {
		t.Fatalf("metadata lost at broker boundary: %+v", got)
	}
}

func TestSourceEnvelopeRejectsMalformedAndOversizedRecords(t *testing.T) {
	good := encodeFixtureEnvelope(1, 1, 0, 1, "boot-A", []byte{1}, []byte{2}, 9)
	bad := append([]byte(nil), good...)
	bad[4] = 2
	if _, err := ReadSourceEnvelope(bytes.NewReader(bad)); err == nil {
		t.Fatal("accepted wrong version")
	}
	bad = encodeFixtureEnvelope(1, 1, 0, 1, "boot-A", make([]byte, 65537), []byte{2}, 9)
	if _, err := ReadSourceEnvelope(bytes.NewReader(bad)); err == nil {
		t.Fatal("accepted oversized config")
	}
	if _, err := ReadSourceEnvelope(bytes.NewReader(good[:len(good)-1])); err == nil {
		t.Fatal("accepted truncated payload")
	}
}

func TestSourceEpochTransitionRequiresIDRAndRejectsOldEpoch(t *testing.T) {
	broker := NewBroker()
	sub, err := broker.Subscribe("wide", Primary)
	if err != nil {
		t.Fatal(err)
	}
	defer sub.Close()
	config := annexB([]byte{0x67, 0x42, 0xe0, 0x1f}, []byte{0x68, 0xce})
	unit := AccessUnit{Feed: "wide", Profile: Primary, SourceEpoch: "a", ClockDomain: string(ClockBoottime), Timestamp: 10, Config: config, Payload: annexB([]byte{0x65, 1}), Keyframe: true}
	if err = broker.Publish(unit); err != nil {
		t.Fatal(err)
	}
	<-sub.queue
	unit.SourceEpoch, unit.Timestamp, unit.Keyframe = "b", 1, false
	unit.Payload = annexB([]byte{0x41, 2})
	if err = broker.Publish(unit); err != nil {
		t.Fatal(err)
	}
	if len(sub.queue) != 0 {
		t.Fatal("P frame crossed epoch transition")
	}
	unit.SourceEpoch, unit.Timestamp = "a", 11
	unit.Keyframe = true
	unit.Payload = annexB([]byte{0x65, 3})
	if err = broker.Publish(unit); err != nil {
		t.Fatal(err)
	}
	if len(sub.queue) != 0 {
		t.Fatal("stale epoch was accepted")
	}
}

func TestDriverSourceEnvelopeIsFencedByOwnerConsent(t *testing.T) {
	server := NewServer(nil)
	defer server.Close()
	grant, err := server.GrantDriver("owner-consent")
	if err != nil {
		t.Fatal(err)
	}
	config := annexB([]byte{0x67, 0x42, 0xe0, 0x1f}, []byte{0x68, 0xce})
	record := encodeFixtureEnvelope(1, 3, 0, 0, "capture", config, annexB([]byte{0x65, 1}), 10)
	binary.BigEndian.PutUint16(record[10:12], ipcV3DriverGrant)
	var extension [8]byte
	binary.BigEndian.PutUint64(extension[:], grant.Epoch)
	record = bytes.Join([][]byte{record[:ipcV3HeaderSize], extension[:], record[ipcV3HeaderSize:]}, nil)
	envelope, err := ReadSourceEnvelope(bytes.NewReader(record))
	if err != nil || envelope.DriverGrantEpoch != grant.Epoch {
		t.Fatalf("driver consent epoch lost: %+v, %v", envelope, err)
	}
	record[6] = 0
	if _, err := ReadSourceEnvelope(bytes.NewReader(record)); err == nil {
		t.Fatal("public feed accepted the protected-driver extension")
	}
	if err := server.broker.PublishEnvelope(envelope); err == nil {
		t.Fatal("ordinary broker ingress admitted protected media")
	}
	sub, err := server.broker.SubscribeDriver(Primary, grant)
	if err != nil {
		t.Fatal(err)
	}
	defer sub.Close()
	if err := server.PublishSourceEnvelope(envelope); err != nil {
		t.Fatal(err)
	}
	select {
	case unit := <-sub.queue:
		if unit.DriverGrant != grant {
			t.Fatalf("published driver frame lost its owner consent: %+v", unit.DriverGrant)
		}
	default:
		t.Fatal("current driver frame was discarded")
	}
	if !server.RevokeDriver(grant) {
		t.Fatal("driver consent revocation failed")
	}
	if _, err := server.GrantDriver("new-owner-consent"); err != nil {
		t.Fatal(err)
	}
	if err := server.PublishSourceEnvelope(envelope); err == nil {
		t.Fatal("previous consent's captured frame entered the new consent")
	}
	demands, current := server.CaptureDemandSnapshot()
	if current == nil || current.Epoch == grant.Epoch {
		t.Fatal("driver demand did not use current owner consent")
	}
	for _, demand := range demands {
		if demand.Feed == "driver" && demand.Subscribers != 0 {
			t.Fatal("stale consent subscription contributed to current driver capture demand")
		}
	}
}

func BenchmarkReadSourceEnvelope(b *testing.B) {
	unit := testIDR()
	payload := append([]byte{0, 0, 0, 1, 0x65}, bytes.Repeat([]byte{0x55}, 64<<10)...)
	record := encodeFixtureEnvelope(1, 0, 0, 0, "boot-A", unit.Config, payload, 1)
	b.ReportAllocs()
	b.SetBytes(int64(len(record)))
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, err := ReadSourceEnvelope(bytes.NewReader(record)); err != nil {
			b.Fatal(err)
		}
	}
}

func TestReadSourceEnvelopeSlicesCannotOverwriteAdjacentFields(t *testing.T) {
	unit := testIDR()
	record := encodeFixtureEnvelope(1, 0, 0, 0, "boot-A", unit.Config, unit.Payload, 1)
	got, err := ReadSourceEnvelope(bytes.NewReader(record))
	if err != nil {
		t.Fatal(err)
	}
	payload := append([]byte(nil), got.Payload...)
	_ = append(got.Config, 0xff)
	if !bytes.Equal(got.Payload, payload) {
		t.Fatal("appending to config modified payload")
	}
}

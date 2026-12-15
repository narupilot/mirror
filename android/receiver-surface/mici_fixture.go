// Command mici_fixture enables a disposable media fixture and issues a one-time
// pairing PIN through the owner's local socket. It is test tooling only.
package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/binary"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net"
	"os"
	"regexp"
	"time"
)

type miciResponse struct {
	OK      bool `json:"ok"`
	Enabled bool `json:"enabled"`
	Devices []struct {
		ID         string `json:"id"`
		Scope      string `json:"scope"`
		ClientType string `json:"client_type"`
	} `json:"devices"`
	PairCode           string `json:"pair_code"`
	PairExpiresSeconds int    `json:"pair_expires_seconds"`
}

func exchange(path, request string) (miciResponse, error) {
	var response miciResponse
	connection, err := net.DialTimeout("unix", path, time.Second)
	if err != nil {
		return response, err
	}
	defer connection.Close()
	if err := connection.SetDeadline(time.Now().Add(time.Second)); err != nil {
		return response, err
	}
	if _, err := fmt.Fprintln(connection, request); err != nil {
		return response, err
	}
	line, err := bufio.NewReaderSize(connection, 4097).ReadBytes('\n')
	if err != nil || len(line) > 4096 {
		return response, errors.New("invalid local response")
	}
	if err := json.Unmarshal(line, &response); err != nil {
		return response, errors.New("invalid local response")
	}
	return response, nil
}

func checkRoad(path string) bool {
	status, err := exchange(path, `{"schema":2,"action":"status"}`)
	return err == nil && status.OK && len(status.Devices) == 1 &&
		len(status.Devices[0].ID) == 22 && status.Devices[0].Scope == "road"
}

func setMedia(path string, enabled bool) bool {
	request := fmt.Sprintf(`{"schema":2,"action":"set_enabled","enabled":%t}`, enabled)
	response, err := exchange(path, request)
	return err == nil && response.OK && response.Enabled == enabled
}

// Mirror the product's one-route directed broadcast on the disposable QEMU
// NAT interface. No endpoint, credentials or arbitrary addresses are accepted.
func checkQEMUDiscovery() bool {
	local := net.IPv4(10, 0, 2, 15)
	sender := net.IPv4(10, 0, 2, 250)
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: local})
	if err != nil {
		return false
	}
	defer conn.Close()
	for attempt := 0; attempt < 3; attempt++ {
		request := make([]byte, 21)
		copy(request, []byte{'C', '5', 'W', 'D', 2})
		if _, err := rand.Read(request[5:]); err != nil {
			return false
		}
		if err := conn.SetDeadline(time.Now().Add(800 * time.Millisecond)); err != nil {
			return false
		}
		if _, err := conn.WriteToUDP(request, &net.UDPAddr{IP: net.IPv4(10, 0, 2, 255), Port: 8770}); err != nil {
			return false
		}
		var reply [24]byte
		n, peer, err := conn.ReadFromUDP(reply[:])
		if err == nil && peer.IP.Equal(sender) && peer.Port == 8770 && n == 23 &&
			bytes.Equal(reply[:21], request) && binary.BigEndian.Uint16(reply[21:23]) == 8769 {
			return true
		}
	}
	return false
}

func issue(clean string) (string, error) {
	enabled, err := exchange(clean, `{"schema":2,"action":"set_enabled","enabled":true}`)
	if err != nil || !enabled.OK || !enabled.Enabled {
		return "", errors.New("synthetic media admission failed")
	}
	issued, err := exchange(clean, `{"schema":2,"action":"issue_pairing"}`)
	if err != nil || !issued.OK || issued.PairExpiresSeconds <= 0 || len(issued.PairCode) != 4 {
		return "", errors.New("synthetic pairing PIN was unavailable")
	}
	for _, digit := range issued.PairCode {
		if digit < '0' || digit > '9' {
			return "", errors.New("synthetic pairing PIN was invalid")
		}
	}
	return issued.PairCode, nil
}

func main() {
	path := flag.String("issue-test-pairing", "", "issue a PIN for the isolated product UI fixture")
	check := flag.String("check-test-road", "", "check the sole synthetic viewer's default road scope")
	disable := flag.String("disable-test-media", "", "disable media for the isolated fixture")
	enable := flag.String("enable-test-media", "", "enable media for the isolated fixture")
	qemuDiscovery := flag.Bool("check-qemu-discovery", false, "check the fixed disposable QEMU directed broadcast")
	flag.Parse()
	if *qemuDiscovery {
		if *path != "" || *check != "" || *disable != "" || *enable != "" || flag.NArg() != 0 ||
			!checkQEMUDiscovery() {
			fmt.Fprintln(os.Stderr, "QEMU directed discovery failed")
			os.Exit(1)
		}
		fmt.Println("SYNTHETIC_QEMU_DIRECTED_DISCOVERY_PASS")
		return
	}
	modes := 0
	for _, value := range []string{*path, *check, *disable, *enable} {
		if value != "" {
			modes++
			*path = value
		}
	}
	if modes != 1 || flag.NArg() != 0 {
		fmt.Fprintln(os.Stderr, "fixture mode required")
		os.Exit(2)
	}
	clean := *path
	if !regexp.MustCompile(`^/data/local/tmp/comma-lan-[0-9a-f]{8}/private/mici\.sock$`).MatchString(clean) {
		os.Exit(2)
	}
	if *check != "" {
		if !checkRoad(clean) {
			os.Exit(1)
		}
		fmt.Println("SYNTHETIC_ROAD_SCOPE_CONFIRMED")
		return
	}
	if *disable != "" || *enable != "" {
		if !setMedia(clean, *enable != "") {
			os.Exit(1)
		}
		fmt.Println("SYNTHETIC_MEDIA_STATE_CONFIRMED")
		return
	}
	code, err := issue(clean)
	if err != nil {
		fmt.Fprintln(os.Stderr, "synthetic pairing setup failed")
		os.Exit(1)
	}
	// The host runner captures this value into its private temporary fixture and
	// never prints or stores it outside the disposable test directory.
	fmt.Printf("PRODUCT_UI_PAIR_PIN=%s\n", code)
}

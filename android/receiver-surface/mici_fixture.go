// Command mici_fixture enables a disposable media fixture and issues a one-time
// pairing PIN through the owner's local socket. It is test tooling only.
package main

import (
	"bufio"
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
		ID         string  `json:"id"`
		Scope      string  `json:"scope"`
		ClientType string  `json:"client_type"`
		Revision   *uint64 `json:"policy_revision"`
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

func grantRoad(path string) bool {
	status, err := exchange(path, `{"schema":2,"action":"status"}`)
	if err != nil || !status.OK || len(status.Devices) != 1 {
		return false
	}
	device := status.Devices[0]
	if device.Scope != "ui" || device.ClientType != "gen5w" || len(device.ID) != 22 || device.Revision == nil {
		return false
	}
	request := fmt.Sprintf(`{"schema":2,"action":"set_device_scope","device_id":%q,"expected_scope":"ui","expected_revision":%d,"scope":"road"}`, device.ID, *device.Revision)
	after, err := exchange(path, request)
	if err != nil || !after.OK || len(after.Devices) != 1 {
		return false
	}
	updated := after.Devices[0]
	return updated.ID == device.ID && updated.Scope == "road" && updated.Revision != nil &&
		*updated.Revision == *device.Revision+1
}

func issue(clean string) (string, error) {
	enabled, err := exchange(clean, `{"schema":2,"action":"set_enabled","enabled":true}`)
	if err != nil || !enabled.OK || !enabled.Enabled {
		return "", errors.New("synthetic media admission failed")
	}
	issued, err := exchange(clean, `{"schema":2,"action":"issue_pairing","target":"gen5w"}`)
	if err != nil || !issued.OK || issued.PairExpiresSeconds <= 0 || len(issued.PairCode) != 8 {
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
	grant := flag.String("grant-test-road", "", "grant road viewing to the sole synthetic Gen5W viewer")
	flag.Parse()
	if (*path == "") == (*grant == "") || flag.NArg() != 0 {
		fmt.Fprintln(os.Stderr, "fixture mode required")
		os.Exit(2)
	}
	if *grant != "" {
		*path = *grant
	}
	clean := *path
	if !regexp.MustCompile(`^/data/local/tmp/comma-lan-[0-9a-f]{8}/private/mici\.sock$`).MatchString(clean) {
		os.Exit(2)
	}
	if *grant != "" {
		if !grantRoad(clean) {
			os.Exit(1)
		}
		fmt.Println("SYNTHETIC_GEN5W_ROAD_GRANTED")
		return
	}
	code, err := issue(clean)
	if err != nil {
		fmt.Fprintln(os.Stderr, "synthetic pairing setup failed")
		os.Exit(1)
	}
	// The host runner captures this value into its private temporary fixture and
	// never prints or stores it outside the disposable test directory.
	fmt.Printf("PRODUCT_UI_PAIR_PIN=%s\n", code[:4]+"-"+code[4:])
}

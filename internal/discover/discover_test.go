package discover

import (
	"errors"
	"testing"
)

// Shape captured from a real `tailscale status --json` (trimmed). Includes a
// phone (android) and an OS-less shared device, both of which must be skipped.
const statusFixture = `{
  "Self": {"HostName": "Bobs-MacStudio", "OS": "macOS", "Online": true,
           "TailscaleIPs": ["100.64.10.1", "fd7a:115c:a1e0::1"]},
  "Peer": {
    "k1": {"HostName": "Bobs-5070", "OS": "windows", "Online": false,
           "TailscaleIPs": ["100.64.10.2", "fd7a:115c:a1e0::2"]},
    "k2": {"HostName": "Nothing Phone (3a)", "OS": "android", "Online": true,
           "TailscaleIPs": ["100.64.10.6"]},
    "k3": {"HostName": "device-of-shared-to-user", "OS": "", "Online": false,
           "TailscaleIPs": ["100.64.10.7"]},
    "k4": {"HostName": "Bob’s MacBook", "OS": "macOS", "Online": false,
           "TailscaleIPs": ["100.64.10.3"]}
  }
}`

func TestParseStatus(t *testing.T) {
	hosts, err := parseStatus([]byte(statusFixture))
	if err != nil {
		t.Fatal(err)
	}
	if len(hosts) != 3 {
		t.Fatalf("want 3 hosts (self + 2 agent-capable peers), got %d: %+v", len(hosts), hosts)
	}
	self := hosts[0]
	if !self.Self || self.Name != "bobs-macstudio" || self.IP != "100.64.10.1" || !self.Online {
		t.Errorf("self parsed wrong: %+v", self)
	}
	// Peers sorted by name: MacBook (unicode apostrophe) sorts after "bobs-5070".
	if hosts[1].Name != "bobs-5070" || hosts[1].OS != "windows" || hosts[1].Online {
		t.Errorf("cuda box parsed wrong: %+v", hosts[1])
	}
	if hosts[2].IP != "100.64.10.3" {
		t.Errorf("macbook parsed wrong: %+v", hosts[2])
	}
}

// A cloned machine reports the same OS hostname as the original; only the
// tailnet DNS name (what the admin console shows) tells the nodes apart.
// Both used to render as "bobs-mini", and the menubar app drew the two
// rows from one entry.
func TestParseStatusDuplicateHostName(t *testing.T) {
	const dup = `{
  "Self": {"HostName": "bobs-mini", "DNSName": "bobs-mini.example.ts.net.",
           "OS": "macOS", "Online": true, "TailscaleIPs": ["100.64.10.4"]},
  "Peer": {
    "k1": {"HostName": "bobs-mini", "DNSName": "bobs-macbook.example.ts.net.",
           "OS": "macOS", "Online": false, "TailscaleIPs": ["100.64.10.3"]}
  }
}`
	hosts, err := parseStatus([]byte(dup))
	if err != nil {
		t.Fatal(err)
	}
	if len(hosts) != 2 || hosts[0].Name != "bobs-mini" || hosts[1].Name != "bobs-macbook" {
		t.Errorf("duplicate OS hostnames must resolve via DNS name: %+v", hosts)
	}
}

func TestParseStatusGarbage(t *testing.T) {
	if _, err := parseStatus([]byte("not json")); err == nil {
		t.Error("garbage must error")
	}
}

func TestStoppedBackendCannotPublishAnEmptyHealthyFleet(t *testing.T) {
	if _, err := parseStatus([]byte(`{"BackendState":"Stopped","Peer":{}}`)); !errors.Is(err, ErrTailnetDisconnected) {
		t.Fatalf("disconnected backend: %v", err)
	}
}

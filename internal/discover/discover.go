// Package discover finds tailnet peers via `tailscale status --json`.
package discover

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"os"
	"os/exec"
	"sort"
	"strings"
	"time"
)

// timeout is the longest a tailscale CLI call may run. It is not a measure of
// "tailscale is down": on macOS the CLI is the GUI app's own binary, and
// starting it on a machine whose cores are all taken took 2.5 to 13 s
// (2026-11-25, load 50 on 12 cores), where it takes 0.1 s on an idle one. A
// caller that cannot wait that long passes a context with its own deadline.
const timeout = 15 * time.Second

// ErrNoTailscale: the tailscale CLI is not installed/found. Callers must
// degrade gracefully (monitor localhost only).
var ErrNoTailscale = errors.New("tailscale CLI not found")

// Host is one tailnet machine that could plausibly run a tailmon agent.
type Host struct {
	Name   string `json:"name"`
	IP     string `json:"ip"` // Tailscale IPv4 (100.64.0.0/10)
	OS     string `json:"os"` // tailscale's notion: "macOS", "windows", "linux"
	Online bool   `json:"online"`
	Self   bool   `json:"self"`
}

// tailscaleCandidates per the plan: PATH first, then the macOS app bundle.
var tailscaleCandidates = []string{
	"tailscale",
	"/Applications/Tailscale.app/Contents/MacOS/Tailscale",
}

type tsPeer struct {
	HostName     string   `json:"HostName"`
	DNSName      string   `json:"DNSName"`
	OS           string   `json:"OS"`
	Online       bool     `json:"Online"`
	TailscaleIPs []string `json:"TailscaleIPs"`
}

var ErrTailnetDisconnected = errors.New("local tailscale is disconnected")

type tsStatus struct {
	BackendState string             `json:"BackendState"`
	Self         *tsPeer            `json:"Self"`
	Peer         map[string]*tsPeer `json:"Peer"`
}

// Hosts returns Self plus every peer whose OS could run a tailmon agent
// (macOS / windows / linux — phones and OS-less shared devices are skipped).
// Self is always first; peers are sorted by name.
func Hosts(ctx context.Context) ([]Host, error) {
	bin := findTailscale()
	if bin == "" {
		return nil, ErrNoTailscale
	}
	out, err := runTailscale(ctx, bin, "status", "--json")
	if err != nil {
		return nil, err
	}
	return parseStatus(out)
}

func parseStatus(out []byte) ([]Host, error) {
	var st tsStatus
	if err := json.Unmarshal(out, &st); err != nil {
		return nil, fmt.Errorf("tailscale status returned non-JSON output (%.60q)", firstLine(out))
	}
	if st.BackendState != "" && st.BackendState != "Running" {
		return nil, fmt.Errorf("%w (%s)", ErrTailnetDisconnected, st.BackendState)
	}
	var hosts []Host
	if st.Self != nil {
		self := hostFromPeer(st.Self)
		self.Self = true
		self.Online = true // we are running on it
		hosts = append(hosts, self)
	}
	var peers []Host
	for _, p := range st.Peer {
		if !agentCapableOS(p.OS) {
			continue
		}
		peers = append(peers, hostFromPeer(p))
	}
	sort.Slice(peers, func(i, j int) bool { return peers[i].Name < peers[j].Name })
	return append(hosts, peers...), nil
}

func hostFromPeer(p *tsPeer) Host {
	return Host{
		Name:   displayName(p),
		IP:     firstIPv4(p.TailscaleIPs),
		OS:     p.OS,
		Online: p.Online,
	}
}

// displayName prefers the first label of the tailnet DNS name over HostName.
// HostName is whatever the OS reports and is not unique: a cloned Mac keeps
// the original's hostname, so two nodes can both say "barathans-mini" while
// the control plane (and the admin console) tells them apart by DNS name.
func displayName(p *tsPeer) string {
	if label, _, _ := strings.Cut(strings.TrimSuffix(p.DNSName, "."), "."); label != "" {
		return strings.ToLower(label)
	}
	return strings.ToLower(p.HostName)
}

func agentCapableOS(os string) bool {
	switch strings.ToLower(os) {
	case "macos", "darwin", "windows", "linux":
		return true
	}
	return false
}

func firstIPv4(ips []string) string {
	for _, s := range ips {
		if a, err := netip.ParseAddr(s); err == nil && a.Is4() {
			return s
		}
	}
	return ""
}

func findTailscale() string {
	for _, c := range tailscaleCandidates {
		if p, err := exec.LookPath(c); err == nil {
			return p
		}
	}
	return ""
}

// runTailscale execs the CLI bounded by timeout (or the caller's earlier
// deadline), with null stdin, discarded stderr, and a proper wait (reap).
func runTailscale(ctx context.Context, bin string, args ...string) ([]byte, error) {
	cctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	cmd := exec.CommandContext(cctx, bin, args...)
	cmd.Stdin = nil
	// The macOS GUI-app CLI misbehaves in shell-less contexts (login items,
	// launchd): without SHLVL in the env it tries to LAUNCH the GUI instead
	// of talking to the running one, printing "The Tailscale GUI failed to
	// start" to stdout with exit 0. Empirically SHLVL is the switch (found
	// by env bisection, Tailscale 1.96.5). Inject it when absent.
	if os.Getenv("SHLVL") == "" {
		cmd.Env = append(os.Environ(), "SHLVL=1")
	}
	return cmd.Output()
}

func firstLine(b []byte) string {
	s := strings.TrimSpace(string(b))
	if i := strings.IndexByte(s, '\n'); i >= 0 {
		s = s[:i]
	}
	return s
}

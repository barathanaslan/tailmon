// Package agent is the tailmon HTTP agent: it serves local stats to the
// tailnet, and the whole-fleet report to the menu bar app on loopback. Security model: NO tokens, NO root — it binds ONLY to the
// machine's Tailscale IP and 127.0.0.1; tailnet membership is the perimeter
// (monitor-only, read-only data).
package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"time"

	"github.com/barathanaslan/tailmon/internal/aggregate"
	"github.com/barathanaslan/tailmon/internal/discover"
	"github.com/barathanaslan/tailmon/internal/port"
	"github.com/barathanaslan/tailmon/internal/sample"
	"github.com/barathanaslan/tailmon/internal/sources"
	"github.com/barathanaslan/tailmon/internal/version"
)

// DefaultPort is the agent's TCP port (see package port).
const DefaultPort = port.Default

// Cache timeouts: one sample is bounded by 10s (the sampler's subprocesses
// carry their own 2s timeouts); one fleet report by the per-peer request
// timeout plus, on the agent's first report only, the wait for discovery.
const (
	sampleTimeout = 10 * time.Second
	fleetTimeout  = 8 * time.Second
)

// Discovery (see roster): the list of machines is asked for again when it is
// discoverTTL old, off the report's path, and one ask may take
// discoverTimeout. Only a report made before any list exists waits, for
// discoverFirstWait. A list that could not be renewed for discoverStaleAfter
// is still used, with a note in the report.
const (
	discoverTTL        = 10 * time.Second // a peer that just came online shows up within ~10s
	discoverTimeout    = 15 * time.Second
	discoverFirstWait  = 3 * time.Second
	discoverStaleAfter = time.Minute
)

// config makes the handler testable: discovery and the peer port can be
// swapped out. The zero value means production behavior.
type config struct {
	ctx         context.Context
	hosts       func(context.Context) ([]discover.Host, error)
	port        int
	fetch       func(ctx context.Context, client *http.Client, ip string, port, top int) (*sample.Stats, error)
	discoverTTL time.Duration // tests: how soon the list is asked for again
	sources     func() ([]sources.Source, error)
}

// server holds the agent's bounded state: one cached full sample, one cached
// lite sample, the last list of tailnet machines, one cached fleet report,
// and one probe verdict per peer.
type server struct {
	mux     *http.ServeMux
	full    *flight[*sample.Stats]
	lite    *flight[*sample.Stats]
	hosts   *roster
	fleet   *flight[*aggregate.Report]
	menu    *menuFleet
	sources *menuSources
	client  *http.Client
}

// Handler returns the agent's HTTP handler:
//
//	GET /stats         full sample (?top=N clamped to [1, MaxTopProcs], default DefaultTopProcs)
//	GET /stats?lite=1  no process enumeration (top_procs empty)
//	GET /health        the agent's own footprint
//	GET /fleet?top=N   the whole tailnet as one report — loopback clients only
//	GET /fleet?mode=menu&procs=local&procs=IP   cached, independent per-device snapshots
func Handler() http.Handler { return newServer(config{}) }

func newServer(cfg config) *server {
	if cfg.hosts == nil {
		cfg.hosts = discover.Hosts
	}
	if cfg.port == 0 {
		cfg.port = port.Default
	}
	if cfg.discoverTTL == 0 {
		cfg.discoverTTL = discoverTTL
	}
	if cfg.sources == nil {
		cfg.sources = func() ([]sources.Source, error) { return sources.Load(sources.Path()) }
	}
	s := &server{mux: http.NewServeMux()}
	s.sources = newMenuSources(cfg.ctx, cfg.sources, sources.Run)
	s.full = newFlight(cacheTTL, sampleTimeout, func(ctx context.Context) (*sample.Stats, error) {
		return sample.CollectTop(ctx, sample.MaxTopProcs)
	})
	s.lite = newFlight(cacheTTL, sampleTimeout, sample.CollectLite)
	s.hosts = newRoster(cfg.discoverTTL, discoverTimeout, discoverFirstWait, discoverStaleAfter, cfg.hosts)
	// One long-lived client for peer fan-out: keep-alive to each peer, at
	// most one idle connection per peer, dropped after 30s idle.
	s.client = aggregate.NewClient()
	src := aggregate.Source{
		Hosts:  s.hosts.get,
		Local:  func(ctx context.Context, _ int) (*sample.Stats, error) { return s.full.get(ctx) },
		Port:   cfg.port,
		Client: s.client,
		Probes: aggregate.NewProbes(),
		Fetch:  cfg.fetch,
	}
	// Peers are always asked for MaxTopProcs so one cached report serves any
	// ?top=N (trimmed at marshal time) — no per-N cache state.
	s.fleet = newFlight(cacheTTL, fleetTimeout, func(ctx context.Context) (*aggregate.Report, error) {
		report := src.Collect(ctx, sample.MaxTopProcs)
		if report.Note == "" {
			report.Note = s.hosts.note()
		}
		return report, nil
	})

	// The menu worker budgets each request through its own context. Reuse the
	// transport and its idle pool without applying the legacy client deadline.
	menuClient := *s.client
	menuClient.Timeout = 0
	s.menu = newMenuFleet(cfg.ctx,
		func(ctx context.Context, h discover.Host, processes bool) (*sample.Stats, error) {
			if h.Self {
				if processes {
					return s.full.get(ctx)
				}
				return s.lite.get(ctx)
			}
			if processes {
				fetch := cfg.fetch
				if fetch == nil {
					fetch = aggregate.FetchStats
				}
				return fetch(ctx, &menuClient, h.IP, cfg.port, sample.MaxTopProcs)
			}
			return aggregate.FetchLiteStats(ctx, &menuClient, h.IP, cfg.port)
		},
		func(ctx context.Context, h discover.Host) bool {
			if h.Self {
				return true
			}
			url := fmt.Sprintf("http://%s:%d/health", h.IP, cfg.port)
			req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
			if err != nil {
				return false
			}
			resp, err := menuClient.Do(req)
			if err != nil {
				return false
			}
			defer resp.Body.Close()
			// Health bodies are small. Drain a bounded amount for connection reuse.
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
			return resp.StatusCode == http.StatusOK
		},
	)

	s.mux.HandleFunc("GET /stats", s.handleStats)
	s.mux.HandleFunc("GET /fleet", s.handleFleet)
	s.mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, sample.SelfStats())
	})
	return s
}

func (s *server) ServeHTTP(w http.ResponseWriter, r *http.Request) { s.mux.ServeHTTP(w, r) }

// closeIdle drops the fan-out client's idle peer connections (tests).
func (s *server) closeIdle() { s.client.CloseIdleConnections() }

func topParam(r *http.Request) int {
	if v := r.URL.Query().Get("top"); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return sample.ClampTop(n)
		}
	}
	return sample.DefaultTopProcs
}

func (s *server) handleStats(w http.ResponseWriter, r *http.Request) {
	if lite := r.URL.Query().Get("lite"); lite == "1" || lite == "true" {
		stats, err := s.lite.get(r.Context())
		if err != nil {
			writeErr(w, http.StatusInternalServerError, err)
			return
		}
		writeJSON(w, stats)
		return
	}
	stats, err := s.full.get(r.Context())
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, trimProcs(stats, topParam(r)))
}

// handleFleet is for the menu bar app on this machine: loopback clients only,
// so a peer can never make this agent fan out across the tailnet.
func (s *server) handleFleet(w http.ResponseWriter, r *http.Request) {
	if !loopbackClient(r) {
		writeErr(w, http.StatusForbidden, errors.New("fleet is served to loopback clients only"))
		return
	}
	var report *aggregate.Report
	var err error
	if r.URL.Query().Get("mode") == "menu" {
		hosts, discoverErr := s.hosts.get(r.Context())
		note, disconnected := s.hosts.condition()
		if discoverErr != nil {
			note = "tailscale unavailable (" + discoverErr.Error() + "); local sample only"
		}
		if r.Context().Err() != nil {
			return
		}
		report = s.menu.report(hosts, note, r.URL.Query()["procs"])
		report.TailnetDisconnected = disconnected
		if report.TailnetDisconnected {
			for i := range report.Hosts {
				if report.Hosts[i].Source != "local" {
					report.Hosts[i].Status = "pending"
				}
			}
		}
		// Sources belong to this machine's own menu. A proxy in front of the
		// agent (tailscale serve) also connects from loopback, but says for whom.
		if r.Header.Get("X-Forwarded-For") == "" {
			report.Hosts = append(report.Hosts, s.sources.results()...)
		}
	} else {
		report, err = s.fleet.get(r.Context())
	}
	if err != nil {
		writeErr(w, http.StatusInternalServerError, err)
		return
	}
	n := topParam(r)
	out := *report
	out.Hosts = make([]aggregate.HostResult, len(report.Hosts))
	for i, h := range report.Hosts {
		if h.Stats != nil {
			h.Stats = trimProcs(h.Stats, n)
		}
		out.Hosts[i] = h
	}
	writeJSON(w, &out)
}

// trimProcs returns a shallow copy with at most n top processes: cached
// values are shared and never mutated.
func trimProcs(st *sample.Stats, n int) *sample.Stats {
	out := *st
	if len(out.TopProcs) > n {
		out.TopProcs = out.TopProcs[:n]
	}
	return &out
}

func loopbackClient(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return false
	}
	a, err := netip.ParseAddr(host)
	return err == nil && a.Unmap().IsLoopback()
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, code int, err error) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": err.Error()})
}

// Run starts the agent and blocks until ctx is canceled, then shuts down
// gracefully. It binds 127.0.0.1:port plus every local Tailscale (CGNAT)
// address. When started at boot (SYSTEM task / launchd) the Tailscale
// interface may not have its address yet, so if no Tailscale bind succeeds
// initially, a retry loop keeps trying every 15s and exits after the first
// success — steady state runs no background work.
func Run(ctx context.Context, port int) error {
	if err := lowerPriority(); err != nil {
		log.Printf("tailmon agent: cannot lower priority (%v)", err)
	}
	srv := &http.Server{
		Handler:           newServer(config{ctx: ctx}),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       60 * time.Second,
	}

	errCh := make(chan error, 8)
	bound := map[string]bool{}
	bind := func(addr string) bool {
		if bound[addr] {
			return true
		}
		ln, err := net.Listen("tcp", addr)
		if err != nil {
			log.Printf("tailmon agent: cannot bind %s (%v)", addr, err)
			return false
		}
		bound[addr] = true
		log.Printf("tailmon agent %s listening on %s", version.Version, ln.Addr())
		go func() {
			if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
				select {
				case errCh <- err:
				default:
				}
			}
		}()
		return true
	}

	bindTailscale := func() bool {
		ok := false
		for _, ip := range tailscaleIPs() {
			if bind(fmt.Sprintf("%s:%d", ip, port)) {
				ok = true
			}
		}
		return ok
	}

	if !bind(fmt.Sprintf("127.0.0.1:%d", port)) {
		return fmt.Errorf("cannot bind 127.0.0.1:%d", port)
	}
	if !bindTailscale() {
		log.Printf("tailmon agent: no Tailscale address yet — retrying every 15s")
		go func() {
			t := time.NewTicker(15 * time.Second)
			defer t.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-t.C:
					if bindTailscale() {
						return
					}
				}
			}
		}()
	}

	select {
	case <-ctx.Done():
		shCtx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		log.Printf("tailmon agent: shutting down")
		return srv.Shutdown(shCtx)
	case err := <-errCh:
		return err
	}
}

var cgnat = netip.MustParsePrefix("100.64.0.0/10")

// tailscaleIPs finds local IPv4 addresses in the Tailscale CGNAT range by
// walking the interfaces — no dependency on the tailscale CLI.
func tailscaleIPs() []string {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return nil
	}
	var out []string
	for _, a := range addrs {
		ipNet, ok := a.(*net.IPNet)
		if !ok {
			continue
		}
		ip4 := ipNet.IP.To4()
		if ip4 == nil {
			continue
		}
		if addr, ok := netip.AddrFromSlice(ip4); ok && cgnat.Contains(addr) {
			out = append(out, addr.String())
		}
	}
	return out
}

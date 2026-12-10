package agent

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/barathanaslan/tailmon/internal/aggregate"
	"github.com/barathanaslan/tailmon/internal/discover"
	"github.com/barathanaslan/tailmon/internal/sample"
)

func TestMenuFleetRetainsSlowSampleAndUpdatesOtherDevices(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		fast := discover.Host{Name: "fast", IP: "100.80.0.1", Online: true}
		slow := discover.Host{Name: "slow", IP: "100.80.0.2", Online: true}
		hosts := []discover.Host{fast, slow}
		calls := make(chan string, 20)
		healthChecks := make(chan string, 4)
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		blockSlow, healthOK := false, true
		fleet := newMenuFleet(ctx, func(ctx context.Context, h discover.Host, processes bool) (*sample.Stats, error) {
			calls <- h.Name
			if h == slow && blockSlow {
				<-ctx.Done()
				return nil, ctx.Err()
			}
			return &sample.Stats{Host: h.Name, SampledAt: time.Now()}, nil
		}, func(_ context.Context, h discover.Host) bool {
			healthChecks <- h.Name
			return healthOK
		})
		read := func() []aggregate.HostResult { return fleet.report(hosts, "", nil).Hosts }

		if first := read(); first[1].Status != "pending" || first[1].Stats != nil {
			t.Fatalf("cold report: %+v", first[1])
		}
		synctest.Wait()
		initial := read()
		if len(calls) != 2 || len(healthChecks) != 0 || initial[1].Stats == nil {
			t.Fatalf("initial refresh: calls=%d checks=%d result=%+v", len(calls), len(healthChecks), initial[1])
		}

		blockSlow = true
		time.Sleep(cacheTTL)
		read() // both refresh, slow remains in flight
		synctest.Wait()
		for i := 0; i < 10; i++ {
			r := read()
			if !r[0].Stats.SampledAt.After(initial[0].Stats.SampledAt) || r[1].Stats != initial[1].Stats {
				t.Fatalf("fast or slow host lost its independent sample: %+v", r)
			}
		}
		if len(calls) != 4 {
			t.Fatalf("polls stacked refreshes: %d calls", len(calls))
		}
		time.Sleep(menuStatsTimeout)
		synctest.Wait()
		r := read()
		if !r[1].StatsStale || r[1].Status != aggregate.StatusLive || r[1].Stats != initial[1].Stats ||
			r[1].StatsReceivedAt == nil || !r[1].StatsReceivedAt.Equal(*initial[1].StatsReceivedAt) {
			t.Fatalf("reachable peer after a failed sample: %+v", r[1])
		}
		if len(healthChecks) != 1 || <-healthChecks != "slow" {
			t.Fatal("health should only be checked after a sample fails")
		}
		synctest.Wait()

		healthOK = false
		for range 2 {
			time.Sleep(cacheTTL)
			read()
			synctest.Wait()
			time.Sleep(menuStatsTimeout)
			synctest.Wait()
		}
		r = read()
		if r[1].Status != aggregate.StatusNoAgent || !r[1].StatsStale || r[1].Stats == nil {
			t.Fatalf("unreachable peer after repeated misses: %+v", r[1])
		}
		synctest.Wait()

		blockSlow = false
		time.Sleep(cacheTTL)
		read()
		synctest.Wait()
		r = read()
		if r[1].Status != aggregate.StatusLive || r[1].StatsStale || r[1].Stats == initial[1].Stats {
			t.Fatalf("recovered peer: %+v", r[1])
		}
	})
}

func TestMenuFleetHTTPRequestsProcessesOnlyForSelectedHost(t *testing.T) {
	queries := make(chan string, 8)
	peer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/stats" {
			t.Errorf("unexpected request: %s", r.URL)
		}
		queries <- r.URL.RawQuery
		s := sample.Stats{Host: "peer", SampledAt: time.Now()}
		if r.URL.Query().Get("top") != "" {
			s.TopProcs = []sample.Proc{{PID: 42}, {PID: 43}}
		}
		writeJSON(w, &s)
	}))
	defer peer.Close()
	ip, portString, _ := net.SplitHostPort(peer.Listener.Addr().String())
	port, _ := strconv.Atoi(portString)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	s := newServer(config{
		ctx:  ctx,
		port: port,
		hosts: func(context.Context) ([]discover.Host, error) {
			return []discover.Host{{Name: "peer", IP: ip, Online: true}}, nil
		},
	})
	defer s.closeIdle()
	srv := httptest.NewServer(s)
	defer srv.Close()

	waitFor := func(query string, ready func(aggregate.HostResult) bool) aggregate.HostResult {
		t.Helper()
		deadline := time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			result := getFleet(t, srv, query).Hosts[0]
			if ready(result) {
				return result
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatal("menu report did not reach expected state")
		return aggregate.HostResult{}
	}

	const base = "?mode=menu&top=1"
	lite := waitFor(base, func(r aggregate.HostResult) bool { return r.Stats != nil })
	if lite.ProcessesCollected == nil || *lite.ProcessesCollected || len(lite.Stats.TopProcs) != 0 || <-queries != "lite=1" {
		t.Fatalf("lite snapshot: %+v", lite)
	}
	full := waitFor(base+"&procs="+ip, func(r aggregate.HostResult) bool {
		return r.ProcessesCollected != nil && *r.ProcessesCollected
	})
	if len(full.Stats.TopProcs) != 1 || !strings.HasPrefix(<-queries, "top=") {
		t.Fatalf("full snapshot: %+v", full)
	}
	closed := getFleet(t, srv, base).Hosts[0]
	if *closed.ProcessesCollected || len(closed.Stats.TopProcs) != 0 {
		t.Fatalf("closed process section must not include cached processes: %+v", closed)
	}
}

func TestMenuPresenceExpiresAndIgnoresOneMiss(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := discover.Host{Name: "box", IP: "100.64.0.2"}
		up := true
		f := newMenuFleet(context.Background(), func(ctx context.Context, _ discover.Host, _ bool) (*sample.Stats, error) {
			if !up {
				return nil, context.DeadlineExceeded
			}
			return &sample.Stats{SampledAt: time.Now()}, nil
		}, func(context.Context, discover.Host) bool { return up })
		read := func(note string) aggregate.HostResult { return f.report([]discover.Host{h}, note, nil).Hosts[0] }
		read("")
		synctest.Wait()
		first := read("")
		up = false
		time.Sleep(cacheTTL)
		read("")
		synctest.Wait()
		miss := read("")
		if miss.Status != aggregate.StatusLive || !miss.PresenceAt.Equal(*first.PresenceAt) {
			t.Fatalf("one miss changed or renewed live evidence: %+v", miss)
		}
		time.Sleep(cacheTTL)
		read("")
		synctest.Wait()
		down := read("")
		if down.Status != aggregate.StatusOffline || !down.PresenceAt.After(*first.PresenceAt) || down.Stats != first.Stats {
			t.Fatalf("expected confirmed offline with historical sample: %+v", down)
		}
		if read("discovery unavailable").Status != "pending" {
			t.Fatal("uncertain discovery certified an offline peer")
		}
		time.Sleep(time.Hour)
		up = true
		if r := read(""); r.Status != "pending" {
			t.Fatalf("old presence replayed on reopen: %+v", r)
		}
		synctest.Wait()
		if r := read(""); r.Status != aggregate.StatusLive || r.StatsStale {
			t.Fatalf("wake: %+v", r)
		}
		time.Sleep(time.Hour)
		if r := read(""); r.Status != "pending" {
			t.Fatalf("cached green survived menu idle: %+v", r)
		}
		synctest.Wait()
	})
}

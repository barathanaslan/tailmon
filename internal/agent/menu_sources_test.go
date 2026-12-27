package agent

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"testing/synctest"
	"time"

	"github.com/barathanaslan/tailmon/internal/aggregate"
	"github.com/barathanaslan/tailmon/internal/discover"
	"github.com/barathanaslan/tailmon/internal/sample"
	"github.com/barathanaslan/tailmon/internal/sources"
)

func TestMenuSourcesKeepTheLastReading(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		src := sources.Source{Name: "far", Command: []string{"x"}, IntervalSec: 60}
		list := []sources.Source{src}
		runs, fail := 0, false
		m := newMenuSources(context.Background(), func() ([]sources.Source, error) { return list, nil },
			func(context.Context, sources.Source) (*sample.Stats, error) {
				runs++
				time.Sleep(time.Second)
				if fail {
					return nil, errors.New("no route")
				}
				return &sample.Stats{Host: "far", OS: "linux", UptimeSec: uint64(runs)}, nil
			})
		// look is an open menu: a report every 2 s for d.
		look := func(d time.Duration) (r aggregate.HostResult) {
			for end := time.Now().Add(d); time.Now().Before(end); time.Sleep(2 * time.Second) {
				r = m.results()[0]
			}
			return r
		}
		if r := m.results()[0]; r.Status != "pending" || r.Stats != nil || r.RefreshSec != 60 {
			t.Fatalf("before the first reading: %+v", r)
		}
		if r := look(50 * time.Second); r.Status != aggregate.StatusLive || r.StatsStale || runs != 1 {
			t.Fatalf("within a minute: %+v, %d runs", r, runs)
		}
		if look(10 * time.Minute); runs != 11 {
			t.Fatalf("a reading a minute, got %d in 10:50", runs)
		}

		// Closed for an hour: nothing runs. Opened: the old reading is there at once.
		before := runs
		time.Sleep(time.Hour)
		if runs != before {
			t.Fatal("ran while nobody looked")
		}
		r := m.results()[0]
		if r.Status != "pending" || !r.StatsStale || r.Stats == nil || r.Stats.UptimeSec != uint64(before) {
			t.Fatalf("reopened: %+v", r)
		}
		if r = look(4 * time.Second); r.Status != aggregate.StatusLive || r.StatsStale || runs != before+1 {
			t.Fatalf("after the new reading: %+v", r)
		}

		// Failing: unreachable after the second miss, still with the last reading.
		fail = true
		if r = look(3 * time.Minute); r.Status != aggregate.StatusUnreachable || r.Stats == nil || !r.StatsStale || r.Error != "no route" {
			t.Fatalf("failing: %+v", r)
		}
		fail = false
		if r = look(30 * time.Second); r.Status != aggregate.StatusLive || r.Error != "" {
			t.Fatalf("recovered: %+v", r)
		}
		list = nil
		if len(m.results()) != 0 || len(m.state) != 0 {
			t.Fatal("a removed source stays")
		}
	})
}

func TestSourcesStayOnThisMachine(t *testing.T) {
	s := newServer(config{
		hosts: func(context.Context) ([]discover.Host, error) { return nil, discover.ErrTailnetDisconnected },
		sources: func() ([]sources.Source, error) {
			return []sources.Source{{Name: "far", Command: []string{"/usr/bin/false"}}}, nil
		},
	})
	defer s.closeIdle()
	names := func(path, forwarded string) map[string]bool {
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.RemoteAddr = "127.0.0.1:5000"
		if forwarded != "" {
			req.Header.Set("X-Forwarded-For", forwarded)
		}
		w := httptest.NewRecorder()
		s.ServeHTTP(w, req)
		var report aggregate.Report
		if err := json.Unmarshal(w.Body.Bytes(), &report); err != nil {
			t.Fatal(err)
		}
		out := map[string]bool{}
		for _, h := range report.Hosts {
			out[h.Host] = true
		}
		return out
	}
	if !names("/fleet?mode=menu", "")["far"] {
		t.Error("the menu does not get the source")
	}
	if names("/fleet?mode=menu", "100.64.0.9")["far"] {
		t.Error("a forwarded request gets the source")
	}
	if names("/fleet", "")["far"] {
		t.Error("the plain fleet report gets the source")
	}
}

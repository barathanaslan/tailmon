package agent

import (
	"context"
	"log"
	"sync"
	"time"

	"github.com/barathanaslan/tailmon/internal/aggregate"
	"github.com/barathanaslan/tailmon/internal/sample"
	"github.com/barathanaslan/tailmon/internal/sources"
)

// sourceRetry: after a failed reading the next try comes sooner than a slow
// source's own interval.
const sourceRetry = 15 * time.Second

// menuSources adds the machines of sources.json to the menu report. Like
// menuFleet it is driven by the reports alone: no timer, at most one command
// per source, and nothing runs while the menu is closed. The last reading is
// kept, so the menu has something to show until the next one is in.
type menuSources struct {
	ctx  context.Context
	load func() ([]sources.Source, error)
	run  func(context.Context, sources.Source) (*sample.Stats, error)

	mu      sync.Mutex
	state   map[string]*sourceState
	last    []sources.Source // the list as last read without an error
	loadErr string
}

type sourceState struct {
	stats    *sample.Stats
	received time.Time
	failedAt time.Time
	err      string
	misses   int
	running  bool
	next     time.Time
}

func newMenuSources(ctx context.Context, load func() ([]sources.Source, error),
	run func(context.Context, sources.Source) (*sample.Stats, error)) *menuSources {
	if ctx == nil {
		ctx = context.Background()
	}
	return &menuSources{ctx: ctx, load: load, run: run, state: map[string]*sourceState{}}
}

func (m *menuSources) results() []aggregate.HostResult {
	now := time.Now()
	list, err := m.load()

	m.mu.Lock()
	defer m.mu.Unlock()
	switch {
	case err == nil:
		m.last, m.loadErr = list, ""
	case err.Error() != m.loadErr:
		m.loadErr = err.Error()
		log.Printf("tailmon agent: sources: %v", err)
	}

	present := map[string]bool{}
	var out []aggregate.HostResult
	for _, src := range m.last {
		present[src.Name] = true
		st := m.state[src.Name]
		if st == nil {
			st = &sourceState{}
			m.state[src.Name] = st
		}
		out = append(out, st.result(src, now))
		if !st.running && !now.Before(st.next) && m.ctx.Err() == nil {
			st.running = true
			go m.refresh(src, st)
		}
	}
	for name, st := range m.state {
		if !present[name] && !st.running {
			delete(m.state, name)
		}
	}
	return out
}

// result: live while the last reading is within its interval (plus the time
// the next one may take), unreachable after two failures in a row, otherwise
// pending: the last reading is shown as what it is, an old one.
func (st *sourceState) result(src sources.Source, now time.Time) aggregate.HostResult {
	window := src.Interval() + 30*time.Second
	r := aggregate.HostResult{Host: src.Name, Status: "pending", Source: aggregate.SourceCommand,
		Error: st.err, Stats: st.stats, RefreshSec: int(src.Interval() / time.Second)}
	fresh := st.stats != nil && now.Sub(st.received) <= window
	switch {
	case st.misses >= 2 && now.Sub(st.failedAt) <= window:
		r.Status = aggregate.StatusUnreachable
	case fresh:
		r.Status = aggregate.StatusLive
	}
	if st.stats != nil {
		received := st.received
		r.StatsReceivedAt = &received
		r.StatsStale = !fresh
		r.OS = st.stats.OS
	}
	return r
}

func (m *menuSources) refresh(src sources.Source, st *sourceState) {
	stats, err := m.run(m.ctx, src)
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now()
	st.running = false
	if err != nil {
		if st.err != err.Error() {
			log.Printf("tailmon agent: source %s: %v", src.Name, err)
		}
		st.misses++
		st.err, st.failedAt = err.Error(), now
		st.next = now.Add(min(sourceRetry, src.Interval()))
		return
	}
	st.stats, st.received, st.err, st.misses = stats, now, "", 0
	st.next = now.Add(src.Interval())
}

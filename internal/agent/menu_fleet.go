package agent

import (
	"context"
	"os"
	"sync"
	"time"

	"github.com/barathanaslan/tailmon/internal/aggregate"
	"github.com/barathanaslan/tailmon/internal/discover"
	"github.com/barathanaslan/tailmon/internal/sample"
)

const (
	menuStatsTimeout  = 4 * time.Second
	menuHealthTimeout = time.Second
	menuSampleMaxAge  = 6 * time.Second
	// Allow a backed-off offline probe (15s), both deadlines and two menu ticks.
	menuPresenceMaxAge = aggregate.ProbeInterval + menuStatsTimeout + menuHealthTimeout + 5*time.Second
)

// menuFleet serves completed readings and starts at most one on-demand
// refresh per device. There is no timer or queue in the agent.
type menuFleet struct {
	ctx    context.Context
	sample func(context.Context, discover.Host, bool) (*sample.Stats, error)
	health func(context.Context, discover.Host) bool

	mu      sync.Mutex
	devices map[string]*menuDevice
}

type menuDevice struct {
	stats       *sample.Stats
	received    time.Time
	processes   bool
	sampleError string
	reachable   bool
	presenceAt  time.Time
	misses      int

	running        bool
	present        bool
	askedProcesses bool
	next           time.Time
}

func newMenuFleet(
	ctx context.Context,
	sample func(context.Context, discover.Host, bool) (*sample.Stats, error),
	health func(context.Context, discover.Host) bool,
) *menuFleet {
	if ctx == nil {
		ctx = context.Background()
	}
	return &menuFleet{ctx: ctx, sample: sample, health: health, devices: make(map[string]*menuDevice)}
}

func menuDeviceKey(h discover.Host) string {
	if h.Self {
		return "local"
	}
	if h.IP != "" {
		return h.IP
	}
	return "name:" + h.Name
}

func (f *menuFleet) report(hosts []discover.Host, note string, processKeys []string) *aggregate.Report {
	now := time.Now()
	report := &aggregate.Report{Schema: sample.SchemaVersion, GeneratedAt: now.UTC(), Note: note}
	if len(hosts) == 0 {
		name, _ := os.Hostname()
		hosts = []discover.Host{{Name: name, Self: true}}
	}
	wanted := make(map[string]bool, len(processKeys))
	for _, key := range processKeys {
		wanted[key] = true
	}

	f.mu.Lock()
	defer f.mu.Unlock()
	if note == "" {
		for _, device := range f.devices {
			device.present = false
		}
	}
	for _, h := range hosts {
		key := menuDeviceKey(h)
		device := f.devices[key]
		if device == nil {
			device = &menuDevice{}
			f.devices[key] = device
		}
		device.present = true
		withProcesses := wanted[key]
		result := device.result(h, withProcesses, now)
		if note != "" && !h.Self && result.Status != aggregate.StatusLive {
			result.Status = "pending" // discovery cannot corroborate a silent peer
		}
		report.Hosts = append(report.Hosts, result)
		backingOff := now.Before(device.next)
		cameOnline := h.Online && device.next.Sub(now) > cacheTTL
		processesOpened := withProcesses && !device.askedProcesses && device.reachable
		if device.running || (backingOff && !cameOnline && !processesOpened) {
			continue
		}
		if f.ctx.Err() == nil && (h.Self || h.IP != "") {
			device.running, device.askedProcesses = true, withProcesses
			go f.refresh(key, device, h, withProcesses)
		}
	}
	for key, device := range f.devices {
		if !device.present && !device.running {
			delete(f.devices, key)
		}
	}
	return report
}

func (d *menuDevice) result(h discover.Host, processes bool, now time.Time) aggregate.HostResult {
	status := "pending"
	source := ""
	switch {
	case h.Self:
		status, source = aggregate.StatusLive, "local" // serving this report proves local presence
	case d.presenceAt.IsZero() || now.Sub(d.presenceAt) > menuPresenceMaxAge:
		// The menu was closed, or no check has completed yet.
	case d.reachable:
		status, source = aggregate.StatusLive, "agent"
	default:
		status = aggregate.StatusOffline
		if h.Online || h.IP == "" {
			status = aggregate.StatusNoAgent
		}
	}

	name := h.Name
	if name == "" && d.stats != nil {
		name = d.stats.Host
	}
	collected := processes && d.processes
	out := aggregate.HostResult{Host: name, IP: h.IP, OS: h.OS, Source: source,
		Status: status, Error: d.sampleError, Stats: d.stats, ProcessesCollected: &collected}
	if !d.presenceAt.IsZero() {
		at := d.presenceAt
		out.PresenceAt = &at
	}
	if d.stats != nil {
		received := d.received
		out.StatsReceivedAt = &received
		out.StatsStale = d.sampleError != "" || now.Sub(received) > menuSampleMaxAge
		if !collected && len(d.stats.TopProcs) > 0 {
			stats := *d.stats
			stats.TopProcs = nil
			out.Stats = &stats
		}
	}
	return out
}

func (f *menuFleet) refresh(key string, d *menuDevice, h discover.Host, processes bool) {
	ctx, cancel := context.WithTimeout(f.ctx, menuStatsTimeout)
	stats, err := f.sample(ctx, h, processes)
	if err == nil {
		err = ctx.Err()
	}
	cancel()

	reachable := err == nil
	if !reachable && f.ctx.Err() == nil {
		ctx, cancel := context.WithTimeout(f.ctx, menuHealthTimeout)
		reachable = f.health(ctx, h)
		cancel()
	}

	f.mu.Lock()
	defer f.mu.Unlock()
	d.running = false
	if !d.present {
		delete(f.devices, key)
		return
	}

	now := time.Now().UTC()
	d.next = now.Add(cacheTTL)
	if reachable {
		d.reachable, d.misses, d.presenceAt = true, 0, now
	} else {
		d.misses++
		if d.misses >= 2 {
			d.reachable, d.misses, d.presenceAt = false, 2, now
			if !h.Online {
				d.next = now.Add(aggregate.ProbeInterval)
			}
		}
	}
	if err != nil {
		d.sampleError = err.Error()
		return
	}
	if d.stats == nil || stats.SampledAt.IsZero() || !d.stats.SampledAt.Equal(stats.SampledAt) {
		d.received = now
	}
	d.stats, d.processes, d.sampleError = stats, processes, ""
}

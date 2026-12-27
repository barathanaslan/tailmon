package sample

import (
	"sort"
	"strconv"
	"strings"
)

// The vendor-neutral half of the Windows GPU reader (gpu_windows.go): what the
// numbers mean, kept free of Windows calls so it is tested everywhere.

// gpuAdapter is one display adapter as Windows describes it.
type gpuAdapter struct {
	luid       string // counterLUID form, the key the performance counters use
	name       string
	dedicated  uint64 // bytes of dedicated video memory
	hardware   bool   // renders on real hardware: not software, not a virtual display
	integrated bool
	tempC      *float64
}

// counterLUID extracts the adapter key from a GPU counter instance name:
//
//	pid_1234_luid_0x00000000_0x00524723_phys_0_eng_3_engtype_Copy
//	luid_0x00000000_0x00524723_phys_0
//
// and formatLUID builds the same key from the two halves.
func counterLUID(instance string) (string, bool) {
	s := strings.ToLower(instance)
	i := strings.Index(s, "luid_0x")
	if i < 0 {
		return "", false
	}
	parts := strings.SplitN(s[i:], "_", 4)
	if len(parts) < 3 {
		return "", false
	}
	hi, err1 := strconv.ParseUint(strings.TrimPrefix(parts[1], "0x"), 16, 32)
	lo, err2 := strconv.ParseUint(strings.TrimPrefix(parts[2], "0x"), 16, 32)
	if err1 != nil || err2 != nil {
		return "", false
	}
	return formatLUID(uint32(hi), uint32(lo)), true
}

func formatLUID(high, low uint32) string {
	return strconv.FormatUint(uint64(high)<<32|uint64(low), 16)
}

// counterEngine is the engine part of a "GPU Engine" instance name: everything
// from "_phys_" on, which leaves out only the process and the adapter.
func counterEngine(instance string) string {
	s := strings.ToLower(instance)
	if i := strings.Index(s, "_phys_"); i >= 0 {
		return s[i:]
	}
	return s
}

// busiestEngine reduces "GPU Engine" readings (one per process and engine) to
// one percentage per adapter the way Task Manager does: add up the processes
// on each engine, then take the busiest engine.
func busiestEngine(readings map[string]float64) map[string]float64 {
	type engine struct{ luid, name string }
	sums := map[engine]float64{}
	for instance, pct := range readings {
		if luid, ok := counterLUID(instance); ok {
			sums[engine{luid, counterEngine(instance)}] += pct
		}
	}
	out := map[string]float64{}
	for e, pct := range sums {
		out[e.luid] = max(out[e.luid], min(pct, 100))
	}
	return out
}

// shownAdapters picks the adapters worth a row: real hardware, largest memory
// first (the menu's one-line cards show the first), and no integrated GPU next
// to a dedicated one.
func shownAdapters(all []gpuAdapter) []gpuAdapter {
	var dedicated, integrated []gpuAdapter
	for _, a := range all {
		switch {
		case !a.hardware:
		case a.integrated:
			integrated = append(integrated, a)
		default:
			dedicated = append(dedicated, a)
		}
	}
	out := dedicated
	if len(out) == 0 {
		out = integrated
	}
	sort.SliceStable(out, func(i, j int) bool { return out[i].dedicated > out[j].dedicated })
	return out
}

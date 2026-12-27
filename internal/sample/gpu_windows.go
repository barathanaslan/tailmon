package sample

import (
	"context"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// GPUs of any vendor, from what Windows itself knows (the sources Task Manager
// uses): the adapters, their memory size and temperature from the display
// kernel (D3DKMT), utilization and memory in use from the performance
// counters (PDH). No subprocess, no vendor tool, no privileges.

var (
	gdi32                 = windows.NewLazySystemDLL("gdi32.dll")
	procEnumAdapters      = gdi32.NewProc("D3DKMTEnumAdapters2")
	procQueryAdapterInfo  = gdi32.NewProc("D3DKMTQueryAdapterInfo")
	procCloseAdapter      = gdi32.NewProc("D3DKMTCloseAdapter")
	pdh                   = windows.NewLazySystemDLL("pdh.dll")
	procPdhOpenQuery      = pdh.NewProc("PdhOpenQueryW")
	procPdhAddCounter     = pdh.NewProc("PdhAddEnglishCounterW")
	procPdhCollect        = pdh.NewProc("PdhCollectQueryData")
	procPdhFormattedArray = pdh.NewProc("PdhGetFormattedCounterArrayW")
	procPdhCloseQuery     = pdh.NewProc("PdhCloseQuery")
)

// KMTQUERYADAPTERINFOTYPE (d3dkmthk.h).
const (
	kmtSegmentSize  = 3  // D3DKMT_SEGMENTSIZEINFO
	kmtRegistryInfo = 8  // D3DKMT_ADAPTERREGISTRYINFO
	kmtAdapterType  = 15 // D3DKMT_ADAPTERTYPE
	kmtPerfData     = 62 // D3DKMT_ADAPTER_PERFDATA
)

// D3DKMT_ADAPTERTYPE bits.
const (
	adapterRenders          = 1 << 0
	adapterSoftware         = 1 << 2
	adapterHybridIntegrated = 1 << 5
	adapterIndirectDisplay  = 1 << 6
)

// integratedMaxMemory: Windows flags integrated GPUs only on hybrid laptops.
// Elsewhere the sign is the small slice of RAM the firmware sets aside.
const integratedMaxMemory = 1 << 30

type kmtAdapterInfo struct {
	Handle   uint32
	LUIDLow  uint32
	LUIDHigh int32
	Sources  uint32
	Precise  int32
}

type kmtEnumAdapters struct {
	Count    uint32
	Adapters *kmtAdapterInfo
}

type kmtQueryAdapterInfo struct {
	Handle uint32
	Type   uint32
	Data   unsafe.Pointer
	Size   uint32
}

type kmtSegmentSizeInfo struct{ DedicatedVideo, DedicatedSystem, Shared uint64 }

type kmtAdapterRegistryInfo struct{ Adapter, Bios, Dac, Chip [windows.MAX_PATH]uint16 }

type kmtAdapterPerfData struct {
	PhysicalAdapterIndex uint32
	MemoryFrequency      uint64
	MaxMemoryFrequency   uint64
	MaxMemoryFrequencyOC uint64
	MemoryBandwidth      uint64
	PCIEBandwidth        uint64
	FanRPM               uint32
	Power                uint32
	Temperature          uint32 // tenths of a degree Celsius
	PowerStateOverride   uint8
}

func queryAdapter[T any](handle, kind uint32) (T, bool) {
	var out T
	q := kmtQueryAdapterInfo{Handle: handle, Type: kind, Data: unsafe.Pointer(&out), Size: uint32(unsafe.Sizeof(out))}
	status, _, _ := procQueryAdapterInfo.Call(uintptr(unsafe.Pointer(&q)))
	return out, status == 0
}

// displayAdapters lists what the display kernel knows. Every handle the
// enumeration opens is closed again before returning.
func displayAdapters() []gpuAdapter {
	if procEnumAdapters.Find() != nil || procQueryAdapterInfo.Find() != nil || procCloseAdapter.Find() != nil {
		return nil
	}
	var e kmtEnumAdapters // without a buffer the call returns the count to allocate
	if status, _, _ := procEnumAdapters.Call(uintptr(unsafe.Pointer(&e))); status != 0 || e.Count == 0 {
		return nil
	}
	infos := make([]kmtAdapterInfo, e.Count)
	e.Adapters = &infos[0]
	if status, _, _ := procEnumAdapters.Call(uintptr(unsafe.Pointer(&e))); status != 0 {
		return nil
	}
	var out []gpuAdapter
	for _, info := range infos[:min(int(e.Count), len(infos))] {
		if a, ok := describeAdapter(info); ok {
			out = append(out, a)
		}
		procCloseAdapter.Call(uintptr(unsafe.Pointer(&info.Handle)))
	}
	return out
}

func describeAdapter(info kmtAdapterInfo) (gpuAdapter, bool) {
	kind, ok := queryAdapter[uint32](info.Handle, kmtAdapterType)
	if !ok {
		return gpuAdapter{}, false
	}
	a := gpuAdapter{
		luid:     formatLUID(uint32(info.LUIDHigh), info.LUIDLow),
		name:     "GPU",
		hardware: kind&adapterRenders != 0 && kind&(adapterSoftware|adapterIndirectDisplay) == 0,
	}
	if !a.hardware {
		return a, true
	}
	if reg, ok := queryAdapter[kmtAdapterRegistryInfo](info.Handle, kmtRegistryInfo); ok {
		if name := windows.UTF16ToString(reg.Adapter[:]); name != "" {
			a.name = name
		}
	}
	if seg, ok := queryAdapter[kmtSegmentSizeInfo](info.Handle, kmtSegmentSize); ok {
		a.dedicated = seg.DedicatedVideo
	}
	a.integrated = kind&adapterHybridIntegrated != 0 || a.dedicated < integratedMaxMemory
	// Drivers that do not report a temperature leave it 0.
	if perf, ok := queryAdapter[kmtAdapterPerfData](info.Handle, kmtPerfData); ok && perf.Temperature > 0 {
		t := round1(float64(perf.Temperature) / 10)
		a.tempC = &t
	}
	return a, true
}

const (
	pdhFmtDouble   = 0x00000200
	pdhFmtNoCap100 = 0x00008000
	pdhMoreData    = 0x800007D2
)

type pdhItem struct {
	Name   *uint16
	Status uint32
	Value  float64
}

// gpuCounters is the one open counter query. Utilization is the change since
// the query's previous reading, so it stays open between samples: bounded
// state, like cpuPrev, and nothing runs while nobody asks.
var gpuCounters struct {
	sync.Mutex
	query, engines, memory uintptr
	at                     time.Time
	util, used             map[string]float64 // last result, by counterLUID
}

// readGPUCounters returns utilization (percent) and dedicated memory in use
// (bytes) per adapter; ok is false when Windows has no such counters (before
// Windows 10 1709, or a pre-WDDM 2.0 driver).
func readGPUCounters(ctx context.Context) (util, used map[string]float64, ok bool) {
	c := &gpuCounters
	c.Lock()
	defer c.Unlock()
	if c.query == 0 && !openGPUCounters() {
		return nil, nil, false
	}
	age := time.Since(c.at)
	if !c.at.IsZero() && age < cpuPrevMinAge && c.util != nil {
		return c.util, c.used, true // a second reader right behind the first
	}
	if c.at.IsZero() || age < cpuPrevMinAge || age > cpuPrevMaxAge {
		if status, _, _ := procPdhCollect.Call(c.query); status != 0 {
			closeGPUCounters()
			return nil, nil, false
		}
		c.at, c.util, c.used = time.Now(), nil, nil
		select {
		case <-time.After(liteWindow):
		case <-ctx.Done():
			return nil, nil, false
		}
	}
	if status, _, _ := procPdhCollect.Call(c.query); status != 0 {
		closeGPUCounters() // reopened by the next sample
		return nil, nil, false
	}
	c.at = time.Now()
	engines, ok1 := counterValues(c.engines)
	memory, ok2 := counterValues(c.memory)
	if !ok1 || !ok2 {
		c.util, c.used = nil, nil
		return nil, nil, false
	}
	c.util, c.used = busiestEngine(engines), map[string]float64{}
	for instance, bytes := range memory {
		if luid, ok := counterLUID(instance); ok {
			c.used[luid] += bytes
		}
	}
	return c.util, c.used, true
}

func openGPUCounters() bool {
	c := &gpuCounters
	for _, p := range []*windows.LazyProc{procPdhOpenQuery, procPdhAddCounter, procPdhCollect, procPdhFormattedArray, procPdhCloseQuery} {
		if p.Find() != nil {
			return false
		}
	}
	if status, _, _ := procPdhOpenQuery.Call(0, 0, uintptr(unsafe.Pointer(&c.query))); status != 0 {
		c.query = 0
		return false
	}
	add := func(path string, counter *uintptr) bool {
		p, _ := windows.UTF16PtrFromString(path)
		status, _, _ := procPdhAddCounter.Call(c.query, uintptr(unsafe.Pointer(p)), 0, uintptr(unsafe.Pointer(counter)))
		return status == 0
	}
	if !add(`\GPU Engine(*)\Utilization Percentage`, &c.engines) ||
		!add(`\GPU Adapter Memory(*)\Dedicated Usage`, &c.memory) {
		closeGPUCounters()
		return false
	}
	return true
}

func closeGPUCounters() {
	c := &gpuCounters
	procPdhCloseQuery.Call(c.query)
	c.query, c.engines, c.memory, c.at, c.util, c.used = 0, 0, 0, time.Time{}, nil, nil
}

// counterValues reads every instance of a wildcard counter. An instance that
// has no value yet (its process started inside the window) is left out.
func counterValues(counter uintptr) (map[string]float64, bool) {
	const format = pdhFmtDouble | pdhFmtNoCap100
	var size, count uint32
	status, _, _ := procPdhFormattedArray.Call(counter, format,
		uintptr(unsafe.Pointer(&size)), uintptr(unsafe.Pointer(&count)), 0)
	if status == 0 {
		return map[string]float64{}, true // no instances
	}
	if uint32(status) != pdhMoreData || size == 0 {
		return nil, false
	}
	// The items come first in the buffer, the names they point to after them.
	itemSize := uint32(unsafe.Sizeof(pdhItem{}))
	buf := make([]pdhItem, (size+itemSize-1)/itemSize)
	status, _, _ = procPdhFormattedArray.Call(counter, format,
		uintptr(unsafe.Pointer(&size)), uintptr(unsafe.Pointer(&count)), uintptr(unsafe.Pointer(&buf[0])))
	if status != 0 || int(count) > len(buf) {
		return nil, false
	}
	out := make(map[string]float64, count)
	for _, item := range buf[:count] {
		if item.Status <= 1 && item.Name != nil { // PDH_CSTATUS_VALID_DATA, _NEW_DATA
			out[windows.UTF16PtrToString(item.Name)] = item.Value
		}
	}
	return out, true
}

func windowsGPUs(ctx context.Context) []GPU {
	gpus := []GPU{}
	adapters := shownAdapters(displayAdapters())
	if len(adapters) == 0 {
		return gpus
	}
	util, used, counted := readGPUCounters(ctx)
	for _, a := range adapters {
		g := GPU{Name: a.name, TempC: a.tempC}
		if a.dedicated > 0 {
			total := a.dedicated / 1024 / 1024
			g.VRAMTotalMB = &total
		}
		if counted {
			// An adapter without engine instances has no process on it: 0.
			pct := round1(util[a.luid])
			g.UtilPct = &pct
			if bytes, ok := used[a.luid]; ok {
				mb := uint64(bytes) / 1024 / 1024
				g.VRAMUsedMB = &mb
			}
		}
		gpus = append(gpus, g)
	}
	return gpus
}

package sample

import (
	"context"
	"testing"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Every sample opens a handle per adapter; none may stay open.
func TestGPUReadsLeaveNoHandles(t *testing.T) {
	windowsGPUs(context.Background()) // loads the DLLs, opens the one query
	before := handleCount(t)
	for range 200 {
		displayAdapters()
	}
	for range 5 {
		gpuCounters.Lock()
		gpuCounters.at = gpuCounters.at.Add(-cpuPrevMinAge) // each one a real reading
		gpuCounters.Unlock()
		readGPUCounters(context.Background())
	}
	if after := handleCount(t); after > before+20 {
		t.Errorf("handles grew from %d to %d", before, after)
	}
}

func handleCount(t *testing.T) uint32 {
	t.Helper()
	var n uint32
	proc := windows.NewLazySystemDLL("kernel32.dll").NewProc("GetProcessHandleCount")
	if err := proc.Find(); err != nil {
		t.Skip(err)
	}
	if ok, _, err := proc.Call(uintptr(windows.CurrentProcess()), uintptr(unsafe.Pointer(&n))); ok == 0 {
		t.Fatal(err)
	}
	return n
}

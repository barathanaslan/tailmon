package sample

import "testing"

func TestCounterLUID(t *testing.T) {
	want := formatLUID(0, 0x524723)
	for _, name := range []string{
		"pid_1234_luid_0x00000000_0x00524723_phys_0_eng_3_engtype_Copy",
		"luid_0x00000000_0x00524723_phys_0",
		"LUID_0X00000000_0X00524723_PHYS_0",
	} {
		if got, ok := counterLUID(name); !ok || got != want {
			t.Errorf("counterLUID(%q) = %q, %v; want %q", name, got, ok, want)
		}
	}
	for _, name := range []string{"", "_Total", "luid_0x", "luid_0x00000000_nothex_phys_0"} {
		if got, ok := counterLUID(name); ok {
			t.Errorf("counterLUID(%q) = %q, want none", name, got)
		}
	}
	if formatLUID(1, 2) == formatLUID(0, 2) {
		t.Error("the high half is ignored")
	}
}

func TestBusiestEngine(t *testing.T) {
	got := busiestEngine(map[string]float64{
		// Two processes share the 3D engine: 30 + 25. Copy alone is 40.
		"pid_1_luid_0x00000000_0x0000000a_phys_0_eng_0_engtype_3D":   30,
		"pid_2_luid_0x00000000_0x0000000a_phys_0_eng_0_engtype_3D":   25,
		"pid_1_luid_0x00000000_0x0000000a_phys_0_eng_1_engtype_Copy": 40,
		// Rounding in the counters can push one engine past 100.
		"pid_3_luid_0x00000000_0x0000000b_phys_0_eng_2_engtype_Compute 0": 70,
		"pid_4_luid_0x00000000_0x0000000b_phys_0_eng_2_engtype_Compute 0": 31,
		"_Total": 99,
	})
	if len(got) != 2 || got[formatLUID(0, 0xa)] != 55 || got[formatLUID(0, 0xb)] != 100 {
		t.Errorf("busiestEngine = %v, want a: 55, b: 100", got)
	}
}

func TestShownAdapters(t *testing.T) {
	const gb = 1 << 30
	virtual := gpuAdapter{name: "virtual display", dedicated: 16 * gb}
	igpu := gpuAdapter{name: "igpu", dedicated: gb / 2, hardware: true, integrated: true}
	small := gpuAdapter{name: "8 GB", dedicated: 8 * gb, hardware: true}
	big := gpuAdapter{name: "16 GB", dedicated: 16 * gb, hardware: true}

	names := func(as []gpuAdapter) (out []string) {
		for _, a := range as {
			out = append(out, a.name)
		}
		return
	}
	if got := names(shownAdapters([]gpuAdapter{virtual, igpu, small, big})); len(got) != 2 || got[0] != "16 GB" || got[1] != "8 GB" {
		t.Errorf("with dedicated cards: %v", got)
	}
	if got := names(shownAdapters([]gpuAdapter{virtual, igpu})); len(got) != 1 || got[0] != "igpu" {
		t.Errorf("integrated only: %v", got)
	}
	if got := shownAdapters([]gpuAdapter{virtual}); len(got) != 0 {
		t.Errorf("virtual only: %v", names(got))
	}
}

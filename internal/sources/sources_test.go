package sources

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestLoad(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sources.json")
	if got, err := Load(path); got != nil || err != nil {
		t.Fatalf("no file: %v, %v", got, err)
	}
	write := func(text string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write(`{"sources":[{"name":"a","command":["x"]},{"name":"b","command":["y","z"],"interval_sec":1}]}`)
	got, err := Load(path)
	if err != nil || len(got) != 2 || got[0].Interval() != DefaultInterval || got[1].Interval() != MinInterval {
		t.Fatalf("%+v, %v", got, err)
	}
	for _, bad := range []string{`{`, `{"sources":[{"name":"a"}]}`, `{"sources":[{"command":["x"]}]}`,
		`{"sources":[{"name":"a","command":["x"]},{"name":"a","command":["y"]}]}`} {
		write(bad)
		if _, err := Load(path); err == nil {
			t.Errorf("accepted %s", bad)
		}
	}
	if runtime.GOOS != "windows" {
		write(`{"sources":[]}`)
		if err := os.Chmod(path, 0o622); err != nil {
			t.Fatal(err)
		}
		if _, err := Load(path); err == nil {
			t.Error("accepted a file other users can write")
		}
	}
}

func TestRun(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("uses sh")
	}
	run := func(script string) (string, error) {
		st, err := Run(context.Background(), Source{Name: "x", Command: []string{"/bin/sh", "-c", script}})
		if err != nil {
			return "", err
		}
		if st.SampledAt.IsZero() {
			t.Error("no sample time")
		}
		return st.Host, nil
	}
	if host, err := run(`echo '{"schema":1,"host":"far","cpu":{"percent":5}}'`); err != nil || host != "far" {
		t.Errorf("good output: %q, %v", host, err)
	}
	if _, err := run(`echo no route >&2; exit 3`); err == nil || !strings.Contains(err.Error(), "no route") {
		t.Errorf("a failure must carry the command's own words: %v", err)
	}
	for _, bad := range []string{`echo hello`, `echo '{"schema":9}'`, `yes | head -c 3000000`} {
		if _, err := run(bad); err == nil {
			t.Errorf("accepted the output of %q", bad)
		}
	}
	// A background child that keeps stdout open must not hold the reading.
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	start := time.Now()
	_, err := Run(ctx, Source{Name: "x", Command: []string{"/bin/sh", "-c", "sleep 5 & sleep 5"}})
	if err == nil || time.Since(start) > 3*time.Second {
		t.Errorf("hung command: %v after %v", err, time.Since(start))
	}
}

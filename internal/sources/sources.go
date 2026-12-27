// Package sources reads machines that run no tailmon agent and need not be on
// the tailnet: a command on this machine prints their stats (the JSON
// `tailmon sample` prints) and the menu shows them like any other device. What
// the command does is the user's business; tailmon only knows its name, how to
// start it and how often.
//
// The list is sources.json in the user's tailmon config folder
// (macOS: ~/Library/Application Support/tailmon):
//
//	{"sources": [{"name": "server", "command": ["/path/to/reader", "arg"], "interval_sec": 60}]}
package sources

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"time"

	"github.com/barathanaslan/tailmon/internal/sample"
)

const (
	DefaultInterval = 60 * time.Second
	MinInterval     = 5 * time.Second
	runTimeout      = 20 * time.Second
	maxOutput       = 1 << 20
	maxSources      = 16
)

// Source is one machine and the command that reads it.
type Source struct {
	Name        string   `json:"name"`
	Command     []string `json:"command"`
	IntervalSec int      `json:"interval_sec"`
}

// Interval is the time between two readings while somebody is looking.
func (s Source) Interval() time.Duration {
	if s.IntervalSec <= 0 {
		return DefaultInterval
	}
	return max(time.Duration(s.IntervalSec)*time.Second, MinInterval)
}

// Path is where the list lives, "" when this user has no config folder.
func Path() string {
	dir, err := os.UserConfigDir()
	if err != nil {
		return ""
	}
	return filepath.Join(dir, "tailmon", "sources.json")
}

// Load reads the list. No file means no sources. The file names programs to
// run, so one that other users can write is refused.
func Load(path string) ([]Source, error) {
	if path == "" {
		return nil, nil
	}
	info, err := os.Stat(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if runtime.GOOS != "windows" && info.Mode().Perm()&0o022 != 0 {
		return nil, fmt.Errorf("%s is writable by other users (chmod 600)", path)
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var file struct {
		Sources []Source `json:"sources"`
	}
	if err := json.Unmarshal(data, &file); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if len(file.Sources) > maxSources {
		return nil, fmt.Errorf("%s: more than %d sources", path, maxSources)
	}
	seen := map[string]bool{}
	for _, s := range file.Sources {
		if s.Name == "" || len(s.Command) == 0 || seen[s.Name] {
			return nil, fmt.Errorf("%s: every source needs its own name and a command", path)
		}
		seen[s.Name] = true
	}
	return file.Sources, nil
}

// Run starts the command once and decodes what it prints. Bounded in time and
// output; the command never inherits stdin and is always reaped.
func Run(ctx context.Context, s Source) (*sample.Stats, error) {
	ctx, cancel := context.WithTimeout(ctx, runTimeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, s.Command[0], s.Command[1:]...)
	var out, errOut limitedBuffer
	cmd.Stdout, cmd.Stderr = &out, &errOut
	cmd.WaitDelay = time.Second // a grandchild holding the pipes cannot hold us
	if err := cmd.Run(); err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if line := lastLine(errOut.Bytes()); line != "" {
			return nil, fmt.Errorf("%w: %s", err, line)
		}
		return nil, err
	}
	var st sample.Stats
	if err := json.Unmarshal(out.Bytes(), &st); err != nil {
		return nil, fmt.Errorf("output is not tailmon stats: %w", err)
	}
	if st.Schema != sample.SchemaVersion {
		return nil, fmt.Errorf("output has schema %d, want %d", st.Schema, sample.SchemaVersion)
	}
	if st.SampledAt.IsZero() {
		st.SampledAt = time.Now().UTC()
	}
	return &st, nil
}

// limitedBuffer keeps the buffer unexported: embedding it would also offer its
// ReadFrom, which io.Copy prefers and which knows no limit.
type limitedBuffer struct{ buf bytes.Buffer }

func (b *limitedBuffer) Bytes() []byte { return b.buf.Bytes() }

func (b *limitedBuffer) Write(p []byte) (int, error) {
	if b.buf.Len()+len(p) > maxOutput {
		return 0, io.ErrShortBuffer
	}
	return b.buf.Write(p)
}

func lastLine(b []byte) string {
	b = bytes.TrimSpace(b)
	if i := bytes.LastIndexByte(b, '\n'); i >= 0 {
		b = b[i+1:]
	}
	return string(b[:min(len(b), 200)])
}

// Package source defines the interface every ingestion source implements and the
// registry the binary looks sources up in. A source is one file that calls Register
// from init().
package source

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"maps"
	"slices"
	"sync"

	"github.com/jackc/pgx/v5/pgxpool"
)

// ErrSkipped, wrapped with a reason, means the source chose not to run (for example, no
// API key is configured). The run is recorded as "skipped" and is not a failure.
var ErrSkipped = errors.New("skipped")

// Counts summarises what a sync run did to the rows it touched.
type Counts struct {
	Inserted  int
	Updated   int
	Unchanged int
	Skipped   int
}

func (c *Counts) Add(o Counts) {
	c.Inserted += o.Inserted
	c.Updated += o.Updated
	c.Unchanged += o.Unchanged
	c.Skipped += o.Skipped
}

// Deps are what a source gets to do its work.
type Deps struct {
	DB  *pgxpool.Pool
	Log *slog.Logger
}

// Source syncs one upstream into Postgres. Sync must be idempotent: running it twice
// against the same upstream data leaves the same rows.
type Source interface {
	Name() string
	Sync(ctx context.Context, deps Deps) (Counts, error)
}

var (
	mu       sync.RWMutex
	registry = map[string]Source{}
)

// Register adds a source; it panics on a duplicate name, which is a programming error.
func Register(s Source) {
	mu.Lock()
	defer mu.Unlock()
	if _, dup := registry[s.Name()]; dup {
		panic(fmt.Sprintf("source %q registered twice", s.Name()))
	}
	registry[s.Name()] = s
}

func Lookup(name string) (Source, error) {
	mu.RLock()
	defer mu.RUnlock()
	if s, ok := registry[name]; ok {
		return s, nil
	}
	return nil, fmt.Errorf("unknown source %q (known: %v)", name, namesLocked())
}

func Names() []string {
	mu.RLock()
	defer mu.RUnlock()
	return namesLocked()
}

func namesLocked() []string {
	return slices.Sorted(maps.Keys(registry))
}

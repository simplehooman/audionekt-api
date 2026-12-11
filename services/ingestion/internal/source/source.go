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
	// Inserted is the number of new rows created during the sync.
	Inserted int
	// Updated is the number of existing rows modified during the sync.
	Updated int
	// Unchanged is the number of existing rows that needed no changes.
	Unchanged int
	// Skipped is the number of upstream records ignored or filtered out.
	Skipped int
}

func (c *Counts) Add(o Counts) {
	c.Inserted += o.Inserted
	c.Updated += o.Updated
	c.Unchanged += o.Unchanged
	c.Skipped += o.Skipped
}

// Deps are what a source gets to do its work.
type Deps struct {
	// DB is the Postgres connection pool used for upserts and run logging.
	DB *pgxpool.Pool
	// Log is the structured logger for sync progress and warnings.
	Log *slog.Logger
}

// Source syncs one upstream into Postgres. Sync must be idempotent: running it twice
// against the same upstream data leaves the same rows.
type Source interface {
	// Name returns the unique registry key for this source.
	Name() string
	// Sync fetches upstream data and upserts it into Postgres.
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

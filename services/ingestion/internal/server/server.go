// Package server is the long-running `serve` mode: a /healthz endpoint, a one-off
// seed of an empty database, a scheduler that runs each source on its interval, and the
// outbox relay.
package server

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/outbox"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/runlog"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/source"
)

// Server runs the ingestion health endpoint, initial database seed, and periodic source syncs.
type Server struct {
	// Addr is the TCP address the HTTP health server binds to.
	Addr string
	// Deps holds the database pool and logger passed to each source sync.
	Deps source.Deps
	// Sources are the ingestion sources scheduled to run periodically.
	Sources []source.Source
	// Interval returns the schedule of a source.
	Interval func(name string) time.Duration
	// Seed runs once, in order, at start-up when the database has no venues.
	Seed []source.Source
	// Relay publishes outbox events every RelayInterval; nil disables it.
	Relay *outbox.Relay
	// RelayInterval is the time between relay runs.
	RelayInterval time.Duration

	// seeding tracks whether the initial seed is currently in progress.
	seeding atomic.Bool
}

// Handler serves /healthz: 200 when Postgres answers, 503 otherwise or while seeding.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		w.Header().Set("Content-Type", "application/json")
		if s.seeding.Load() {
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write([]byte(`{"status":"SEEDING"}`))
			return
		}
		if err := s.Deps.DB.Ping(ctx); err != nil {
			s.Deps.Log.Warn("health check failed", "error", err)
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write([]byte(`{"status":"DOWN"}`))
			return
		}
		_, _ = w.Write([]byte(`{"status":"UP"}`))
	})
	return mux
}

// Run serves HTTP and schedules syncs until ctx is cancelled, then shuts down
// gracefully: stops accepting requests and waits for in-flight syncs.
func (s *Server) Run(ctx context.Context) error {
	ln, err := (&net.ListenConfig{}).Listen(ctx, "tcp", s.Addr)
	if err != nil {
		return err
	}
	srv := &http.Server{Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second}
	s.Deps.Log.Info("serving", "addr", ln.Addr().String(), "sources", names(s.Sources), "seed", names(s.Seed))

	if len(s.Seed) > 0 {
		s.seeding.Store(true)
	}
	var wg sync.WaitGroup
	if s.Relay != nil {
		wg.Go(func() { s.Relay.Run(ctx, s.RelayInterval) })
	}
	wg.Go(func() {
		if len(s.Seed) > 0 {
			s.seed(ctx)
			s.seeding.Store(false)
		}
		for _, src := range s.Sources {
			wg.Go(func() { s.schedule(ctx, src) })
		}
	})

	serveErr := make(chan error, 1)
	go func() { serveErr <- srv.Serve(ln) }()

	select {
	case err := <-serveErr:
		return err
	case <-ctx.Done():
	}
	s.Deps.Log.Info("shutting down")
	shutdownCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer cancel()
	err = srv.Shutdown(shutdownCtx)
	wg.Wait()
	if errors.Is(err, http.ErrServerClosed) {
		err = nil
	}
	return err
}

// seed runs Seed for serve, logging a failure; serve carries on either way.
func (s *Server) seed(ctx context.Context) {
	if _, err := Seed(ctx, s.Deps, s.Seed); err != nil {
		s.Deps.Log.Error("seed failed", "error", err)
	}
}

// Seed runs each of srcs once, in order, if there are no venues yet, and reports whether
// it ran. A failed source is logged and recorded in ingestion_runs, and the seed carries
// on with the next one; Seed returns the first failure.
func Seed(ctx context.Context, deps source.Deps, srcs []source.Source) (bool, error) {
	var seeded bool
	if err := deps.DB.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM venues)`).Scan(&seeded); err != nil {
		return false, fmt.Errorf("seed check: %w", err)
	}
	if seeded {
		deps.Log.Info("database has venues: no seed needed")
		return false, nil
	}
	deps.Log.Info("database has no venues: seeding", "sources", names(srcs))
	start := time.Now()
	var first error
	for _, src := range srcs {
		if err := ctx.Err(); err != nil {
			return true, err
		}
		if _, err := runlog.Run(ctx, deps, src); err != nil && first == nil {
			first = fmt.Errorf("seed %s: %w", src.Name(), err)
		}
	}
	deps.Log.Info("seed finished", "duration_ms", time.Since(start).Milliseconds())
	return true, first
}

func (s *Server) interval(name string) time.Duration {
	if s.Interval != nil {
		if d := s.Interval(name); d > 0 {
			return d
		}
	}
	return 24 * time.Hour
}

// schedule runs src whenever it is due: one interval after its last successful (or
// skipped) run, so restarts don't re-run every source. Runs of one source never overlap.
func (s *Server) schedule(ctx context.Context, src source.Source) {
	interval := s.interval(src.Name())
	wait := s.untilDue(ctx, src.Name(), interval)
	timer := time.NewTimer(wait)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		// Failures are logged and recorded in ingestion_runs; the next interval retries.
		_, _ = runlog.Run(ctx, s.Deps, src)
		timer.Reset(interval)
	}
}

func (s *Server) untilDue(ctx context.Context, name string, interval time.Duration) time.Duration {
	var last *time.Time
	if err := s.Deps.DB.QueryRow(ctx, `
		SELECT max(finished_at) FROM ingestion_runs WHERE source = $1 AND status IN ('succeeded', 'skipped')`,
		name).Scan(&last); err != nil || last == nil {
		return 0
	}
	wait := interval - time.Since(*last)
	if wait > 0 {
		s.Deps.Log.Info("next run scheduled", "source", name, "in", wait.Round(time.Second).String())
		return wait
	}
	return 0
}

func names(srcs []source.Source) []string {
	out := make([]string, len(srcs))
	for i, s := range srcs {
		out[i] = s.Name()
	}
	return out
}

// Discard is a logger for tests.
var Discard = slog.New(slog.DiscardHandler)

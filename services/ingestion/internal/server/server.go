// Package server is the long-running `serve` mode: a /healthz endpoint plus a
// scheduler that runs each configured source on an interval.
package server

import (
	"context"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"sync"
	"time"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/runlog"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/source"
)

type Server struct {
	Addr     string
	Deps     source.Deps
	Sources  []source.Source
	Interval time.Duration
}

// Handler serves /healthz: 200 when Postgres answers, 503 otherwise.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		w.Header().Set("Content-Type", "application/json")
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
	s.Deps.Log.Info("serving", "addr", ln.Addr().String(), "sources", names(s.Sources), "interval", s.Interval.String())

	var wg sync.WaitGroup
	for _, src := range s.Sources {
		wg.Go(func() { s.schedule(ctx, src) })
	}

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

// schedule runs src now and then every Interval. Runs of one source never overlap.
func (s *Server) schedule(ctx context.Context, src source.Source) {
	ticker := time.NewTicker(s.Interval)
	defer ticker.Stop()
	for {
		// Failures are logged and recorded in ingestion_runs; the next tick retries.
		_, _ = runlog.Run(ctx, s.Deps, src)
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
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

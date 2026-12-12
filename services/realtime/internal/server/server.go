// Package server serves the realtime HTTP endpoints: the authenticated /ws upgrade plus
// /healthz and /readyz.
package server

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"time"

	"github.com/coder/websocket"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/auth"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/config"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/hub"
)

// Authenticator resolves a session cookie value to its user.
type Authenticator interface {
	// Authenticate returns the session's user, auth.ErrUnauthenticated, or an upstream error.
	Authenticate(ctx context.Context, session string) (auth.User, error)
}

// Pinger reports whether a dependency is reachable.
type Pinger interface {
	// Ping returns nil when the dependency answers.
	Ping(ctx context.Context) error
}

// Server wires configuration, session checks, presence and the hub into HTTP handlers.
type Server struct {
	// Config is the service configuration.
	Config config.Config
	// Auth validates session cookies against the core API.
	Auth Authenticator
	// Presence records connections in Redis.
	Presence hub.Presence
	// Redis is checked by /readyz.
	Redis Pinger
	// Hub owns this instance's connections.
	Hub *hub.Hub
	// Log receives structured logs.
	Log *slog.Logger
	// Now returns the current time; nil means time.Now.
	Now func() time.Time
}

// Handler returns the HTTP routes.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /ws", s.ws)
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, http.StatusOK, map[string]string{"status": "UP"})
	})
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		defer cancel()
		if err := s.Redis.Ping(ctx); err != nil {
			s.Log.Warn("readiness: redis unreachable", "error", err)
			writeJSON(w, http.StatusServiceUnavailable, map[string]string{"status": "DOWN", "redis": "DOWN"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]string{"status": "UP", "redis": "UP"})
	})
	return mux
}

// ws authorizes the handshake (origin, then session) before upgrading. Rejections are
// plain HTTP responses: 403 for an origin outside REALTIME_ALLOWED_ORIGINS, 401 for a
// missing or invalid session, 503 when the core API can't be reached.
func (s *Server) ws(w http.ResponseWriter, r *http.Request) {
	origin := r.Header.Get("Origin")
	if !s.originAllowed(origin) {
		s.Log.Info("ws rejected", "reason", "origin", "origin", origin)
		writeJSON(w, http.StatusForbidden, map[string]string{"error": "origin not allowed"})
		return
	}
	cookie, err := r.Cookie(s.Config.SessionCookie)
	if err != nil || cookie.Value == "" {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "not signed in"})
		return
	}
	user, err := s.Auth.Authenticate(r.Context(), cookie.Value)
	switch {
	case errors.Is(err, auth.ErrUnauthenticated):
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "not signed in"})
		return
	case err != nil:
		s.Log.Error("ws session check failed", "error", err)
		writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": "session check unavailable"})
		return
	}
	if s.Hub.Closing() {
		writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": "shutting down"})
		return
	}
	// Origin is already checked above against the exact allow-list.
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
	if err != nil {
		s.Log.Info("ws upgrade failed", "error", err)
		return
	}
	now := s.Now
	if now == nil {
		now = time.Now
	}
	s.Hub.Serve(conn, user.ID, hub.Options{
		PingInterval:    s.Config.PingInterval,
		PongTimeout:     s.Config.PongTimeout,
		WriteTimeout:    s.Config.WriteTimeout,
		SendBuffer:      s.Config.SendBuffer,
		MaxMessageBytes: s.Config.MaxMessageBytes,
	}, s.Presence, s.Log, now)
}

func (s *Server) originAllowed(origin string) bool {
	for _, o := range s.Config.AllowedOrigins {
		if origin == o {
			return true
		}
	}
	return false
}

// Run listens on Config.HTTPAddr until ctx ends, then stops accepting requests and closes
// every WebSocket with 1001 (going away) within Config.ShutdownTimeout.
func (s *Server) Run(ctx context.Context) error {
	srv := &http.Server{
		Addr:              s.Config.HTTPAddr,
		Handler:           s.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		BaseContext:       func(net.Listener) context.Context { return context.WithoutCancel(ctx) },
	}
	errc := make(chan error, 1)
	go func() {
		s.Log.Info("listening", "addr", s.Config.HTTPAddr)
		errc <- srv.ListenAndServe()
	}()
	select {
	case err := <-errc:
		return err
	case <-ctx.Done():
	}
	s.Log.Info("shutting down", "connections", s.Hub.Count())
	sctx, cancel := context.WithTimeout(context.Background(), s.Config.ShutdownTimeout)
	defer cancel()
	err := errors.Join(srv.Shutdown(sctx), s.Hub.Shutdown(sctx))
	if errors.Is(err, http.ErrServerClosed) {
		err = nil
	}
	return err
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

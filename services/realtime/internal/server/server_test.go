package server

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/redis/go-redis/v9"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/auth"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/config"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/hub"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/presence"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/testredis"
)

var rdb *redis.Client

func TestMain(m *testing.M) { testredis.Main(m, &rdb) }

const (
	origin  = "http://localhost:3000"
	cookie  = "AUDIONEKT_SESSION"
	session = "good-session"
)

// env is one test's realtime server, fake core API and presence store.
type env struct {
	// url is the realtime server's base URL.
	url string
	// srv is the server under test.
	srv *Server
	// pres reads presence from the test Redis.
	pres *presence.Store
	// userID is the user the fake core API returns for the good session.
	userID string
}

func newEnv(t *testing.T, tweak func(*config.Config)) *env {
	t.Helper()
	userID := "user-" + strings.ReplaceAll(t.Name(), "/", "-")
	core := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, err := r.Cookie(cookie)
		if r.URL.Path != "/me" || r.Header.Get("X-Audionekt-Client") != "bff" || err != nil || c.Value != session {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_, _ = io.WriteString(w, `{"id":"`+userID+`","handle":"arun"}`)
	}))
	t.Cleanup(core.Close)
	cfg := config.Config{
		CoreAPIURL:      core.URL,
		SessionCookie:   cookie,
		AllowedOrigins:  []string{origin},
		PingInterval:    time.Hour,
		PongTimeout:     time.Second,
		WriteTimeout:    time.Second,
		SendBuffer:      8,
		MaxMessageBytes: 1024,
		PresenceTTL:     time.Minute,
		ShutdownTimeout: 5 * time.Second,
	}
	if tweak != nil {
		tweak(&cfg)
	}
	pres := presence.New(rdb, cfg.PresenceTTL)
	s := &Server{
		Config:   cfg,
		Auth:     auth.New(cfg.CoreAPIURL, cfg.SessionCookie, nil),
		Presence: pres,
		Redis:    pres,
		Hub:      hub.New(),
		Log:      slog.New(slog.NewJSONHandler(io.Discard, nil)),
	}
	ts := httptest.NewServer(s.Handler())
	t.Cleanup(func() {
		_ = s.Hub.Shutdown(context.Background())
		ts.Close()
	})
	return &env{url: ts.URL, srv: s, pres: pres, userID: userID}
}

// dial opens /ws and returns the connection, the handshake's HTTP status and any error.
func (e *env) dial(t *testing.T, origin, sess string) (*websocket.Conn, int, error) {
	t.Helper()
	h := http.Header{}
	if origin != "" {
		h.Set("Origin", origin)
	}
	if sess != "" {
		h.Set("Cookie", cookie+"="+sess)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, resp, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(e.url, "http")+"/ws", &websocket.DialOptions{HTTPHeader: h})
	if c != nil {
		t.Cleanup(func() { _ = c.CloseNow() })
	}
	status := 0
	if resp != nil {
		status = resp.StatusCode
		if resp.Body != nil {
			_ = resp.Body.Close()
		}
	}
	return c, status, err
}

func readMessage(t *testing.T, c *websocket.Conn) hub.Message {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	typ, b, err := c.Read(ctx)
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	if typ != websocket.MessageText {
		t.Fatalf("message type %v", typ)
	}
	var m hub.Message
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatal(err)
	}
	return m
}

// closeStatus reads until the server closes the connection and returns its status.
func closeStatus(t *testing.T, c *websocket.Conn) websocket.StatusCode {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	for {
		if _, _, err := c.Read(ctx); err != nil {
			return websocket.CloseStatus(err)
		}
	}
}

func eventually(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func (e *env) connections(t *testing.T) []string {
	t.Helper()
	ids, err := e.pres.Connections(context.Background(), e.userID)
	if err != nil {
		t.Fatal(err)
	}
	return ids
}

func TestHandshakeRejections(t *testing.T) {
	e := newEnv(t, nil)
	for _, tc := range []struct {
		name, origin, session string
		want                  int
	}{
		{"no origin", "", session, http.StatusForbidden},
		{"wrong origin", "https://evil.example", session, http.StatusForbidden},
		{"origin prefix", origin + ".evil.example", session, http.StatusForbidden},
		{"missing session", origin, "", http.StatusUnauthorized},
		{"invalid session", origin, "forged", http.StatusUnauthorized},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c, status, err := e.dial(t, tc.origin, tc.session)
			if err == nil || c != nil {
				t.Fatal("handshake should fail")
			}
			if status != tc.want {
				t.Fatalf("status = %d, want %d", status, tc.want)
			}
		})
	}
	if n := e.srv.Hub.Count(); n != 0 {
		t.Fatalf("rejected handshakes left %d connections", n)
	}
}

func TestCoreAPIDownIs503(t *testing.T) {
	e := newEnv(t, func(c *config.Config) { c.CoreAPIURL = "http://127.0.0.1:1" })
	e.srv.Auth = auth.New("http://127.0.0.1:1", cookie, nil)
	_, status, err := e.dial(t, origin, session)
	if err == nil || status != http.StatusServiceUnavailable {
		t.Fatalf("want 503, got %d %v", status, err)
	}
}

func TestHelloAndPresence(t *testing.T) {
	e := newEnv(t, nil)
	e.srv.Now = func() time.Time { return time.Date(2026, 12, 11, 12, 0, 0, 0, time.UTC) }
	c, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	m := readMessage(t, c)
	if m.Type != "hello" || m.ID == "" {
		t.Fatalf("first message = %+v", m)
	}
	data := m.Data.(map[string]any)
	if data["server_time"] != "2026-12-11T12:00:00Z" || data["connection_id"] == "" {
		t.Fatalf("hello data = %v", data)
	}
	connID := data["connection_id"].(string)
	if ids := e.connections(t); len(ids) != 1 || ids[0] != connID {
		t.Fatalf("presence = %v, want [%s]", ids, connID)
	}

	// A second tab adds a second connection; each disconnect removes only its own entry.
	c2, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	readMessage(t, c2)
	eventually(t, "two connections", func() bool { return len(e.connections(t)) == 2 })
	if n := e.srv.Hub.Send(e.userID, hub.NewMessage("test", map[string]string{"k": "v"})); n != 2 {
		t.Fatalf("Send reached %d connections", n)
	}
	if got := readMessage(t, c); got.Type != "test" {
		t.Fatalf("got %+v", got)
	}

	_ = c.Close(websocket.StatusNormalClosure, "bye")
	eventually(t, "presence removed", func() bool { ids := e.connections(t); return len(ids) == 1 && ids[0] != connID })
	_ = c2.Close(websocket.StatusNormalClosure, "bye")
	eventually(t, "all presence removed", func() bool { return len(e.connections(t)) == 0 })
	eventually(t, "hub empty", func() bool { return e.srv.Hub.Count() == 0 })
}

func TestClientPingGetsPong(t *testing.T) {
	e := newEnv(t, nil)
	c, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	readMessage(t, c)
	if err := c.Write(context.Background(), websocket.MessageText, []byte(`{"type":"ping"}`)); err != nil {
		t.Fatal(err)
	}
	if m := readMessage(t, c); m.Type != "pong" {
		t.Fatalf("got %+v", m)
	}
}

func TestClientMessagesOtherThanPingClose(t *testing.T) {
	e := newEnv(t, nil)
	for _, msg := range []string{`{"type":"subscribe"}`, `not json`} {
		c, _, err := e.dial(t, origin, session)
		if err != nil {
			t.Fatal(err)
		}
		readMessage(t, c)
		if err := c.Write(context.Background(), websocket.MessageText, []byte(msg)); err != nil {
			t.Fatal(err)
		}
		if got := closeStatus(t, c); got != websocket.StatusPolicyViolation {
			t.Fatalf("%s: close status %v", msg, got)
		}
	}
	eventually(t, "presence removed", func() bool { return len(e.connections(t)) == 0 })
}

func TestMaxMessageSize(t *testing.T) {
	e := newEnv(t, nil)
	c, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	readMessage(t, c)
	big := `{"type":"ping","pad":"` + strings.Repeat("x", 2048) + `"}`
	_ = c.Write(context.Background(), websocket.MessageText, []byte(big))
	if got := closeStatus(t, c); got != websocket.StatusMessageTooBig {
		t.Fatalf("close status %v", got)
	}
}

func TestHeartbeatTimeout(t *testing.T) {
	e := newEnv(t, func(c *config.Config) {
		c.PingInterval = 100 * time.Millisecond
		c.PongTimeout = 100 * time.Millisecond
	})
	c, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	_ = c
	// The client never reads, so it never answers pings.
	eventually(t, "connection registered", func() bool { return e.srv.Hub.Count() == 1 })
	eventually(t, "dead connection dropped", func() bool { return e.srv.Hub.Count() == 0 })
	eventually(t, "presence removed", func() bool { return len(e.connections(t)) == 0 })
}

func TestHeartbeatKeepsLiveConnection(t *testing.T) {
	e := newEnv(t, func(c *config.Config) {
		c.PingInterval = 50 * time.Millisecond
		c.PongTimeout = 500 * time.Millisecond
		c.PresenceTTL = 300 * time.Millisecond
	})
	c, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	readMessage(t, c)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { _, _, _ = c.Read(ctx) }() // reading answers pings
	time.Sleep(800 * time.Millisecond)
	if e.srv.Hub.Count() != 1 || len(e.connections(t)) != 1 {
		t.Fatal("live connection should survive past several ping intervals and the presence TTL")
	}
}

func TestSlowClientIsDisconnected(t *testing.T) {
	e := newEnv(t, func(c *config.Config) { c.SendBuffer = 2 })
	c, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	eventually(t, "connection registered", func() bool { return e.srv.Hub.Count() == 1 })
	big := map[string]string{"pad": strings.Repeat("x", 256<<10)}
	for range 200 {
		e.srv.Hub.Send(e.userID, hub.NewMessage("test", big))
	}
	eventually(t, "slow connection dropped", func() bool { return e.srv.Hub.Count() == 0 })
	_ = c.CloseNow()
}

func TestShutdownSendsGoingAway(t *testing.T) {
	e := newEnv(t, nil)
	c, _, err := e.dial(t, origin, session)
	if err != nil {
		t.Fatal(err)
	}
	readMessage(t, c)
	done := make(chan websocket.StatusCode, 1)
	go func() { done <- closeStatus(t, c) }()
	if err := e.srv.Hub.Shutdown(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := <-done; got != websocket.StatusGoingAway {
		t.Fatalf("close status %v", got)
	}
	if len(e.connections(t)) != 0 {
		t.Fatal("presence left after shutdown")
	}
	if _, status, err := e.dial(t, origin, session); err == nil || status != http.StatusServiceUnavailable {
		t.Fatalf("new connections should get 503 after shutdown, got %d %v", status, err)
	}
}

// failingPinger is a Redis that is never reachable.
type failingPinger struct{}

func (failingPinger) Ping(context.Context) error { return errors.New("down") }

func TestHealthAndReadiness(t *testing.T) {
	e := newEnv(t, nil)
	get := func(path string) int {
		resp, err := http.Get(e.url + path) //nolint:noctx // test helper
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}
	if get("/healthz") != http.StatusOK || get("/readyz") != http.StatusOK {
		t.Fatal("healthz and readyz should be 200 with Redis up")
	}
	e.srv.Redis = failingPinger{}
	if get("/readyz") != http.StatusServiceUnavailable || get("/healthz") != http.StatusOK {
		t.Fatal("readyz should be 503 with Redis down; healthz stays 200")
	}
}

func TestRunShutsDownOnCancel(t *testing.T) {
	e := newEnv(t, nil)
	e.srv.Config.HTTPAddr = "127.0.0.1:0"
	ctx, cancel := context.WithCancel(context.Background())
	errc := make(chan error, 1)
	go func() { errc <- e.srv.Run(ctx) }()
	time.Sleep(100 * time.Millisecond)
	cancel()
	select {
	case err := <-errc:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Run did not return after cancel")
	}
}

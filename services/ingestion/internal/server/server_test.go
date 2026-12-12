package server

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/source"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/testdb"
)

var db *testdb.DB

func TestMain(m *testing.M) { testdb.Main(m, &db) }

func TestHealthzUp(t *testing.T) {
	s := &Server{Deps: source.Deps{DB: db.Pool, Log: Discard}}
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/healthz", nil))
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"UP"`) {
		t.Errorf("got %d %s", rec.Code, rec.Body)
	}
}

func TestHealthzDownWhenDatabaseUnreachable(t *testing.T) {
	pool, err := pgxpool.New(context.Background(), "postgres://x:x@127.0.0.1:1/x?connect_timeout=1")
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	s := &Server{Deps: source.Deps{DB: pool, Log: Discard}}
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/healthz", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Errorf("got %d", rec.Code)
	}
}

func TestRunSchedulesSourcesAndShutsDown(t *testing.T) {
	db.Truncate(t, "ingestion_runs")
	ctx, cancel := context.WithCancel(context.Background())
	s := &Server{
		Addr:     "127.0.0.1:0",
		Deps:     source.Deps{DB: db.Pool, Log: Discard},
		Sources:  []source.Source{source.Noop{}},
		Interval: func(string) time.Duration { return 50 * time.Millisecond },
	}
	done := make(chan error, 1)
	go func() { done <- s.Run(ctx) }()

	deadline := time.Now().Add(10 * time.Second)
	for {
		var n int
		if err := db.Pool.QueryRow(ctx,
			`SELECT count(*) FROM ingestion_runs WHERE source = 'noop' AND status = 'succeeded'`).Scan(&n); err != nil {
			t.Fatal(err)
		}
		if n >= 2 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("only %d scheduled runs", n)
		}
		time.Sleep(20 * time.Millisecond)
	}

	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(15 * time.Second):
		t.Fatal("Run did not return after cancel")
	}
	var running int
	if err := db.Pool.QueryRow(context.Background(),
		`SELECT count(*) FROM ingestion_runs WHERE status = 'running'`).Scan(&running); err != nil {
		t.Fatal(err)
	}
	if running != 0 {
		t.Errorf("%d runs left running after shutdown", running)
	}
}

type recorder struct {
	name    string
	order   *[]string
	mu      *sync.Mutex
	release chan struct{}
}

func (r recorder) Name() string { return r.name }
func (r recorder) Sync(context.Context, source.Deps) (source.Counts, error) {
	if r.release != nil {
		<-r.release
	}
	r.mu.Lock()
	*r.order = append(*r.order, r.name)
	r.mu.Unlock()
	return source.Counts{}, nil
}

func healthz(t *testing.T, s *Server) (int, string) {
	t.Helper()
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, httptest.NewRequestWithContext(t.Context(), http.MethodGet, "/healthz", nil))
	return rec.Code, rec.Body.String()
}

func TestSeedRunsInOrderOnEmptyDatabaseAndHoldsHealth(t *testing.T) {
	db.Truncate(t, "shows", "venues", "ingestion_runs")
	var order []string
	var mu sync.Mutex
	release := make(chan struct{})
	s := &Server{
		Addr: "127.0.0.1:0", Deps: source.Deps{DB: db.Pool, Log: Discard},
		Seed: []source.Source{
			recorder{"seed-a", &order, &mu, release}, recorder{"seed-b", &order, &mu, nil}, recorder{"seed-c", &order, &mu, nil},
		},
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- s.Run(ctx) }()

	deadline := time.Now().Add(5 * time.Second)
	for code, body := healthz(t, s); code != http.StatusServiceUnavailable || !strings.Contains(body, "SEEDING"); code, body = healthz(t, s) {
		if time.Now().After(deadline) {
			t.Fatalf("healthz while seeding = %d %s", code, body)
		}
		time.Sleep(10 * time.Millisecond)
	}
	close(release)
	for code, _ := healthz(t, s); code != http.StatusOK; code, _ = healthz(t, s) {
		if time.Now().After(deadline) {
			t.Fatal("healthz never came up after the seed")
		}
		time.Sleep(10 * time.Millisecond)
	}
	mu.Lock()
	got := strings.Join(order, ",")
	mu.Unlock()
	if got != "seed-a,seed-b,seed-c" {
		t.Errorf("seed order = %s", got)
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestSeedSkippedWhenVenuesExist(t *testing.T) {
	db.Truncate(t, "shows", "venues", "ingestion_runs")
	if _, err := db.Pool.Exec(context.Background(), `
		INSERT INTO venues (name, location, metro_id, source, source_id)
		SELECT 'Metro', ST_MakePoint(-87.6582, 41.9497)::geography, id, 'ticketmaster', 'x' FROM metros WHERE slug = 'chicago'`); err != nil {
		t.Fatal(err)
	}
	var order []string
	var mu sync.Mutex
	ran, err := Seed(context.Background(), source.Deps{DB: db.Pool, Log: Discard}, []source.Source{recorder{"seed-a", &order, &mu, nil}})
	if ran || err != nil || len(order) != 0 {
		t.Errorf("Seed with venues present = %v, %v; ran %v", ran, err, order)
	}
}

// failing is a source whose sync always fails.
type failing struct {
	// name is the source name.
	name string
}

func (f failing) Name() string { return f.name }
func (f failing) Sync(context.Context, source.Deps) (source.Counts, error) {
	return source.Counts{}, errors.New("boom")
}

func TestSeedCarriesOnAfterAFailureAndReturnsIt(t *testing.T) {
	db.Truncate(t, "shows", "venues", "ingestion_runs")
	var order []string
	var mu sync.Mutex
	srcs := []source.Source{recorder{"seed-a", &order, &mu, nil}, failing{"seed-bad"}, recorder{"seed-c", &order, &mu, nil}}
	ran, err := Seed(context.Background(), source.Deps{DB: db.Pool, Log: Discard}, srcs)
	if !ran || err == nil || !strings.Contains(err.Error(), "seed-bad") {
		t.Fatalf("Seed = %v, %v; want ran and the seed-bad failure", ran, err)
	}
	if got := strings.Join(order, ","); got != "seed-a,seed-c" {
		t.Errorf("ran %s, want seed-a,seed-c", got)
	}
	var status string
	if err := db.Pool.QueryRow(context.Background(), `SELECT status FROM ingestion_runs WHERE source = 'seed-bad'`).Scan(&status); err != nil || status != "failed" {
		t.Errorf("seed-bad run = %q, %v; want failed", status, err)
	}
}

func TestUntilDueUsesLastSuccessfulRun(t *testing.T) {
	db.Truncate(t, "ingestion_runs")
	s := &Server{Deps: source.Deps{DB: db.Pool, Log: Discard}}
	ctx := context.Background()
	if d := s.untilDue(ctx, "osm", time.Hour); d != 0 {
		t.Errorf("never run: due in %s", d)
	}
	if _, err := db.Pool.Exec(ctx, `
		INSERT INTO ingestion_runs (source, status, started_at, finished_at) VALUES
		    ('osm', 'succeeded', now() - interval '20 minutes', now() - interval '20 minutes'),
		    ('osm', 'failed', now() - interval '1 minute', now() - interval '1 minute')`); err != nil {
		t.Fatal(err)
	}
	if d := s.untilDue(ctx, "osm", time.Hour); d < 39*time.Minute || d > 40*time.Minute {
		t.Errorf("due in %s, want ~40m", d)
	}
	if d := s.untilDue(ctx, "osm", 10*time.Minute); d != 0 {
		t.Errorf("overdue: due in %s", d)
	}
}

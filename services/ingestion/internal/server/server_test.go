package server

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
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
		Interval: 50 * time.Millisecond,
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

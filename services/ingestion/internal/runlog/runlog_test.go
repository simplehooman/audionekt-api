package runlog

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"testing"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/source"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/testdb"
)

var db *testdb.DB

func TestMain(m *testing.M) { testdb.Main(m, &db) }

type fake struct {
	counts source.Counts
	err    error
}

func (fake) Name() string { return "fake" }
func (f fake) Sync(context.Context, source.Deps) (source.Counts, error) {
	return f.counts, f.err
}

type run struct {
	status                                string
	inserted, updated, unchanged, skipped int
	errText                               *string
	finished                              bool
}

func lastRun(t *testing.T) run {
	t.Helper()
	var r run
	err := db.Pool.QueryRow(context.Background(), `
		SELECT status, inserted, updated, unchanged, skipped, error, finished_at IS NOT NULL
		FROM ingestion_runs WHERE source = 'fake' ORDER BY started_at DESC LIMIT 1`,
	).Scan(&r.status, &r.inserted, &r.updated, &r.unchanged, &r.skipped, &r.errText, &r.finished)
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func deps() source.Deps { return source.Deps{DB: db.Pool, Log: slog.New(slog.DiscardHandler)} }

func TestRunRecordsSuccess(t *testing.T) {
	db.Truncate(t, "ingestion_runs")
	want := source.Counts{Inserted: 3, Updated: 2, Unchanged: 1, Skipped: 4}
	got, err := Run(context.Background(), deps(), fake{counts: want})
	if err != nil || got != want {
		t.Fatalf("Run = %+v, %v", got, err)
	}
	r := lastRun(t)
	if r.status != "succeeded" || !r.finished || r.errText != nil ||
		r.inserted != 3 || r.updated != 2 || r.unchanged != 1 || r.skipped != 4 {
		t.Errorf("run = %+v", r)
	}
}

func TestRunRecordsFailure(t *testing.T) {
	db.Truncate(t, "ingestion_runs")
	_, err := Run(context.Background(), deps(), fake{counts: source.Counts{Inserted: 1}, err: errors.New("upstream 500")})
	if err == nil {
		t.Fatal("expected the sync error")
	}
	r := lastRun(t)
	if r.status != "failed" || !r.finished || r.errText == nil || *r.errText != "upstream 500" || r.inserted != 1 {
		t.Errorf("run = %+v", r)
	}
}

func TestRunFinishesAfterCancel(t *testing.T) {
	db.Truncate(t, "ingestion_runs")
	ctx, cancel := context.WithCancel(context.Background())
	cancelling := cancelSource{cancel: cancel}
	if _, err := Run(ctx, deps(), cancelling); !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v", err)
	}
	if r := lastRun(t); r.status != "failed" || !r.finished {
		t.Errorf("run = %+v", r)
	}
}

type cancelSource struct{ cancel context.CancelFunc }

func (cancelSource) Name() string { return "fake" }
func (c cancelSource) Sync(ctx context.Context, _ source.Deps) (source.Counts, error) {
	c.cancel()
	return source.Counts{}, ctx.Err()
}

func TestRunRecordsSkipAsNotAnError(t *testing.T) {
	db.Truncate(t, "ingestion_runs")
	_, err := Run(context.Background(), deps(), fake{err: fmt.Errorf("no API key: %w", source.ErrSkipped)})
	if err != nil {
		t.Fatalf("err = %v", err)
	}
	r := lastRun(t)
	if r.status != "skipped" || !r.finished || r.errText == nil || *r.errText != "no API key: skipped" {
		t.Errorf("run = %+v", r)
	}
}

type blocking struct{ started, release chan struct{} }

func (blocking) Name() string { return "fake" }
func (b blocking) Sync(context.Context, source.Deps) (source.Counts, error) {
	close(b.started)
	<-b.release
	return source.Counts{Inserted: 1}, nil
}

func TestRunSkipsWhileAnotherRunHoldsTheLock(t *testing.T) {
	db.Truncate(t, "ingestion_runs")
	b := blocking{started: make(chan struct{}), release: make(chan struct{})}
	done := make(chan error, 1)
	go func() { _, err := Run(context.Background(), deps(), b); done <- err }()
	<-b.started

	if _, err := Run(context.Background(), deps(), fake{counts: source.Counts{Inserted: 9}}); err != nil {
		t.Fatal(err)
	}
	if r := lastRun(t); r.status != "skipped" || r.errText == nil || r.inserted != 0 {
		t.Errorf("overlapping run = %+v", r)
	}
	close(b.release)
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	// The lock is released: the next run goes through.
	if _, err := Run(context.Background(), deps(), fake{counts: source.Counts{Inserted: 2}}); err != nil {
		t.Fatal(err)
	}
	if r := lastRun(t); r.status != "succeeded" || r.inserted != 2 {
		t.Errorf("run after release = %+v", r)
	}
}

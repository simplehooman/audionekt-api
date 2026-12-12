package outbox

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Publisher sends events to the exchange.
type Publisher interface {
	// Publish sends body with routing key key and message ID id, and returns once the broker confirmed it.
	Publish(ctx context.Context, key, id string, body []byte) error
}

// Relay publishes unpublished ingestion_outbox rows in order and deletes old published ones.
type Relay struct {
	// DB is the Postgres pool holding ingestion_outbox.
	DB *pgxpool.Pool
	// Publisher sends the events.
	Publisher Publisher
	// Log receives relay progress and failures.
	Log *slog.Logger
	// Batch is how many rows one transaction relays; 0 means 100.
	Batch int
	// Retention is how long published rows are kept.
	Retention time.Duration
}

// relayLock is the advisory lock that keeps relays (serve's loop, sync's flush) from
// running at once, so rows go out in order.
const relayLock int64 = 0x696e676573742d72 // "ingest-r"

// pending is an unpublished outbox row.
type pending struct {
	// id is the event ID, also the AMQP message ID.
	id string
	// eventType is the routing key.
	eventType string
	// payload is the envelope as stored.
	payload []byte
}

// Flush publishes every unpublished row, oldest first, and returns how many it published.
// It stops at the first failure: rows published before it are marked, the rest stay for
// the next try. If another relay is running it returns 0 and leaves the rows to that one.
func (r *Relay) Flush(ctx context.Context) (int, error) {
	total := 0
	for {
		n, more, err := r.batch(ctx)
		total += n
		if err != nil || !more {
			return total, err
		}
	}
}

func (r *Relay) batch(ctx context.Context) (int, bool, error) {
	size := r.Batch
	if size <= 0 {
		size = 100
	}
	tx, err := r.DB.Begin(ctx)
	if err != nil {
		return 0, false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var locked bool
	if err := tx.QueryRow(ctx, `SELECT pg_try_advisory_xact_lock($1)`, relayLock).Scan(&locked); err != nil {
		return 0, false, err
	}
	if !locked {
		return 0, false, nil
	}
	rows, err := tx.Query(ctx, `
		SELECT id::text, type, payload FROM ingestion_outbox
		WHERE published_at IS NULL ORDER BY created_at, id LIMIT $1`, size)
	if err != nil {
		return 0, false, err
	}
	batch, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (pending, error) {
		var p pending
		err := row.Scan(&p.id, &p.eventType, &p.payload)
		return p, err
	})
	if err != nil {
		return 0, false, err
	}

	published := make([]string, 0, len(batch))
	var publishErr error
	for _, p := range batch {
		if publishErr = r.Publisher.Publish(ctx, p.eventType, p.id, p.payload); publishErr != nil {
			break
		}
		published = append(published, p.id)
	}
	if len(published) > 0 {
		if _, err := tx.Exec(ctx, `UPDATE ingestion_outbox SET published_at = now() WHERE id = ANY($1::uuid[])`, published); err != nil {
			return 0, false, err
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return 0, false, err
	}
	if publishErr != nil {
		return len(published), false, fmt.Errorf("publish: %w", publishErr)
	}
	return len(published), len(batch) == size, nil
}

// Cleanup deletes rows published longer than Retention ago and returns how many.
func (r *Relay) Cleanup(ctx context.Context) (int64, error) {
	tag, err := r.DB.Exec(ctx, `
		DELETE FROM ingestion_outbox WHERE published_at < now() - make_interval(secs => $1)`, r.Retention.Seconds())
	if err != nil {
		return 0, err
	}
	return tag.RowsAffected(), nil
}

// Drain is what a one-shot command (`sync`, `seed`) runs before it exits: Flush, then
// Cleanup, which runs even if Flush failed. It returns how many rows each published and
// deleted, and both errors.
func (r *Relay) Drain(ctx context.Context) (published int, deleted int64, err error) {
	published, flushErr := r.Flush(ctx)
	deleted, cleanupErr := r.Cleanup(ctx)
	if cleanupErr != nil {
		cleanupErr = fmt.Errorf("cleanup: %w", cleanupErr)
	}
	return published, deleted, errors.Join(flushErr, cleanupErr)
}

// Run flushes every interval, and cleans up hourly, until ctx is cancelled. Failures are
// logged; the next tick retries.
func (r *Relay) Run(ctx context.Context, interval time.Duration) {
	var cleaned time.Time
	timer := time.NewTimer(0)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		n, err := r.Flush(ctx)
		switch {
		case err != nil && ctx.Err() == nil:
			r.Log.Warn("outbox relay failed; unpublished events stay for the next try", "published", n, "error", err)
		case n > 0:
			r.Log.Info("outbox events published", "events", n)
		}
		if time.Since(cleaned) >= time.Hour {
			if n, err := r.Cleanup(ctx); err != nil && ctx.Err() == nil {
				r.Log.Warn("outbox cleanup failed", "error", err)
			} else if n > 0 {
				r.Log.Info("outbox cleanup", "deleted", n)
			}
			cleaned = time.Now()
		}
		timer.Reset(interval)
	}
}

// Package runlog runs a source and records the run in ingestion_runs.
package runlog

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/source"
)

// Run executes one sync of s, recording a row in ingestion_runs: inserted as
// "running" before the sync starts, finished as "succeeded", "failed" or "skipped"
// (source.ErrSkipped, which Run does not return as an error) after.
//
// Runs of one source never overlap, across processes too (a `sync` next to `serve`):
// a session advisory lock is held for the run, and a run that cannot take it is
// recorded as skipped.
func Run(ctx context.Context, deps source.Deps, s source.Source) (source.Counts, error) {
	log := deps.Log.With("source", s.Name())

	conn, err := deps.DB.Acquire(ctx)
	if err != nil {
		return source.Counts{}, fmt.Errorf("run lock: %w", err)
	}
	defer conn.Release()
	var locked bool
	if err := conn.QueryRow(ctx, `SELECT pg_try_advisory_lock(hashtext('ingestion:' || $1))`, s.Name()).Scan(&locked); err != nil {
		return source.Counts{}, fmt.Errorf("run lock: %w", err)
	}
	if !locked {
		const reason = "another run of this source is in progress"
		log.Warn("sync skipped", "reason", reason)
		_, err := deps.DB.Exec(ctx, `
			INSERT INTO ingestion_runs (source, status, finished_at, error) VALUES ($1, 'skipped', now(), $2)`,
			s.Name(), reason)
		return source.Counts{}, err
	}
	defer func() {
		unlockCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		_, _ = conn.Exec(unlockCtx, `SELECT pg_advisory_unlock(hashtext('ingestion:' || $1))`, s.Name())
	}()

	var id string
	if err := deps.DB.QueryRow(ctx,
		`INSERT INTO ingestion_runs (source) VALUES ($1) RETURNING id`, s.Name(),
	).Scan(&id); err != nil {
		return source.Counts{}, fmt.Errorf("start run log: %w", err)
	}
	log = log.With("run_id", id)
	log.Info("sync started")
	start := time.Now()

	counts, syncErr := s.Sync(ctx, source.Deps{DB: deps.DB, Log: log})

	status, errText := "succeeded", (*string)(nil)
	if syncErr != nil {
		status = "failed"
		if errors.Is(syncErr, source.ErrSkipped) {
			status = "skipped"
		}
		msg := syncErr.Error()
		errText = &msg
	}
	// Record the outcome even if ctx was cancelled mid-sync.
	finishCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 10*time.Second)
	defer cancel()
	_, finishErr := deps.DB.Exec(finishCtx, `
		UPDATE ingestion_runs
		SET finished_at = now(), status = $2, inserted = $3, updated = $4, unchanged = $5, skipped = $6, error = $7
		WHERE id = $1`,
		id, status, counts.Inserted, counts.Updated, counts.Unchanged, counts.Skipped, errText)
	if finishErr != nil {
		finishErr = fmt.Errorf("finish run log: %w", finishErr)
	}

	attrs := []any{
		"status", status, "duration_ms", time.Since(start).Milliseconds(),
		"inserted", counts.Inserted, "updated", counts.Updated,
		"unchanged", counts.Unchanged, "skipped", counts.Skipped,
	}
	switch {
	case status == "skipped":
		log.Warn("sync skipped", append(attrs, "reason", syncErr.Error())...)
		syncErr = nil
	case syncErr != nil:
		log.Error("sync failed", append(attrs, "error", syncErr)...)
	default:
		log.Info("sync finished", attrs...)
	}
	return counts, errors.Join(syncErr, finishErr)
}

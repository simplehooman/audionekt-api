-- One row per ingestion sync run (services/ingestion), for operators to see what ran,
-- what changed and what failed.

CREATE TABLE ingestion_runs (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    source      text NOT NULL,
    started_at  timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    status      text NOT NULL DEFAULT 'running',
    inserted    integer NOT NULL DEFAULT 0,
    updated     integer NOT NULL DEFAULT 0,
    unchanged   integer NOT NULL DEFAULT 0,
    skipped     integer NOT NULL DEFAULT 0,
    error       text,
    CONSTRAINT ingestion_runs_status_check CHECK (status IN ('running', 'succeeded', 'failed', 'skipped')),
    CONSTRAINT ingestion_runs_finished_check CHECK ((status = 'running') = (finished_at IS NULL))
);

CREATE INDEX ingestion_runs_source_started_at_idx ON ingestion_runs (source, started_at DESC);

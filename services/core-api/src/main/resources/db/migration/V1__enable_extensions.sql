-- Baseline: extensions only, no domain tables.
-- postgis: geography(Point, 4326) columns and spatial indexes (docs/conventions/database.md).
-- pgcrypto: crypto helpers; gen_random_uuid() itself is built into Postgres 13+.
CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

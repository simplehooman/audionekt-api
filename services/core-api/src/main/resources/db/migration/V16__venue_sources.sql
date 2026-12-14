-- Allow venues from OpenStreetMap and Overture Maps alongside Ticketmaster, and track
-- per-source provenance, license and attribution in venue_sources (mirroring place_sources).

ALTER TABLE venues DROP CONSTRAINT venues_source_check;
ALTER TABLE venues ADD CONSTRAINT venues_source_check
    CHECK (source IN ('ticketmaster', 'osm', 'overture', 'user'));

CREATE INDEX venues_name_trgm_idx ON venues USING gin (name gin_trgm_ops);

CREATE TABLE venue_sources (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    venue_id       uuid NOT NULL REFERENCES venues (id) ON DELETE CASCADE,
    source         text NOT NULL,
    source_id      text NOT NULL,
    license        text NOT NULL,
    attribution    text NOT NULL,
    raw            jsonb NOT NULL,
    last_synced_at timestamptz NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT venue_sources_source_check CHECK (source IN ('ticketmaster', 'osm', 'overture')),
    CONSTRAINT venue_sources_source_source_id_key UNIQUE (source, source_id)
);

CREATE INDEX venue_sources_venue_id_idx ON venue_sources (venue_id);

-- Backfill one venue_sources row for every existing Ticketmaster venue.
INSERT INTO venue_sources (venue_id, source, source_id, license, attribution, raw, last_synced_at)
SELECT id,
       source,
       source_id,
       'Ticketmaster Terms of Use',
       'Ticketmaster',
       '{}'::jsonb,
       coalesce(last_synced_at, updated_at, created_at)
FROM venues
WHERE source = 'ticketmaster' AND source_id IS NOT NULL
ON CONFLICT (source, source_id) DO NOTHING;

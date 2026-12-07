-- Places on the map (places module): one row per real-world place, plus one place_sources
-- row per source record, so OSM and Overture can describe the same store without
-- duplicating it.

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE TABLE places (
    id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name          text NOT NULL,
    category      text NOT NULL,
    address_line1 text,
    address_line2 text,
    city          text,
    state         text,
    postal_code   text,
    country       text,
    location      geography(Point, 4326) NOT NULL,
    metro_id      uuid NOT NULL REFERENCES metros (id),
    website       text,
    phone         text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT places_category_check
        CHECK (category IN ('recording_studio', 'rehearsal_space', 'record_store', 'instrument_store'))
);

CREATE INDEX places_location_idx ON places USING gist (location);
CREATE INDEX places_name_trgm_idx ON places USING gin (name gin_trgm_ops);
CREATE INDEX places_metro_id_category_idx ON places (metro_id, category);

CREATE TABLE place_sources (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    place_id       uuid NOT NULL REFERENCES places (id) ON DELETE CASCADE,
    source         text NOT NULL,
    source_id      text NOT NULL,
    license        text NOT NULL,
    attribution    text NOT NULL,
    raw            jsonb NOT NULL,
    last_synced_at timestamptz NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT place_sources_source_check CHECK (source IN ('osm', 'overture')),
    CONSTRAINT place_sources_source_source_id_key UNIQUE (source, source_id)
);

CREATE INDEX place_sources_place_id_idx ON place_sources (place_id);

-- Venues and their shows (events module). Phase 1 rows come from Ticketmaster; `source`
-- also allows 'user' so Phase 3 DIY shows can extend these tables without a rewrite.

CREATE TABLE venues (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name           text NOT NULL,
    address_line1  text,
    address_line2  text,
    city           text,
    state          text,
    postal_code    text,
    country        text,
    location       geography(Point, 4326) NOT NULL,
    metro_id       uuid NOT NULL REFERENCES metros (id),
    url            text,
    image_url      text,
    source         text NOT NULL,
    source_id      text,
    last_synced_at timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT venues_source_check CHECK (source IN ('ticketmaster', 'user')),
    CONSTRAINT venues_source_id_required CHECK (source = 'user' OR source_id IS NOT NULL),
    CONSTRAINT venues_source_source_id_key UNIQUE (source, source_id)
);

CREATE INDEX venues_location_idx ON venues USING gist (location);
CREATE INDEX venues_metro_id_idx ON venues (metro_id);

CREATE TABLE shows (
    id             uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    venue_id       uuid NOT NULL REFERENCES venues (id),
    name           text NOT NULL,
    -- UTC instant. When the source has a date but no time yet (TBA), this is local midnight
    -- of local_date and time_tba is true.
    starts_at      timestamptz NOT NULL,
    local_date     date NOT NULL,
    timezone       text NOT NULL,
    time_tba       boolean NOT NULL DEFAULT false,
    status         text NOT NULL DEFAULT 'scheduled',
    genre          text,
    sub_genre      text,
    performers     text[] NOT NULL DEFAULT '{}',
    ticket_url     text,
    image_url      text,
    source         text NOT NULL,
    source_id      text,
    last_synced_at timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT shows_status_check CHECK (status IN ('scheduled', 'postponed', 'rescheduled', 'cancelled')),
    CONSTRAINT shows_source_check CHECK (source IN ('ticketmaster', 'user')),
    CONSTRAINT shows_source_id_required CHECK (source = 'user' OR source_id IS NOT NULL),
    CONSTRAINT shows_source_source_id_key UNIQUE (source, source_id)
);

CREATE INDEX shows_venue_id_starts_at_idx ON shows (venue_id, starts_at);
CREATE INDEX shows_starts_at_idx ON shows (starts_at);

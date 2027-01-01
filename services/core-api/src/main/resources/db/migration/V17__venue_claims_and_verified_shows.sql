-- Venue claims, venue managers, and verified venue shows (S3).
-- Modelled on place claims (V13). Verified venue shows are public, at the venue's public
-- location, and counted in tiles.venues; other user-created shows stay out of tiles.

ALTER TABLE venues
    ADD COLUMN description text,
    ADD COLUMN claimed_at  timestamptz;

CREATE TABLE venue_claims (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    venue_id    uuid        NOT NULL REFERENCES venues (id) ON DELETE CASCADE,
    claimant_id uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    evidence    text        NOT NULL,
    status      text        NOT NULL DEFAULT 'pending',
    reviewer_id uuid        REFERENCES users (id) ON DELETE SET NULL,
    review_note text,
    reviewed_at timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT venue_claims_status_check CHECK (status IN ('pending', 'approved', 'rejected')),
    CONSTRAINT venue_claims_reviewed_check CHECK ((status = 'pending') = (reviewed_at IS NULL))
);

-- One pending claim per user per venue.
CREATE UNIQUE INDEX venue_claims_one_pending_idx ON venue_claims (venue_id, claimant_id) WHERE status = 'pending';
CREATE INDEX venue_claims_claimant_idx ON venue_claims (claimant_id, created_at DESC, id DESC);
CREATE INDEX venue_claims_pending_idx ON venue_claims (created_at, id) WHERE status = 'pending';

CREATE TABLE venue_managers (
    venue_id   uuid        NOT NULL REFERENCES venues (id) ON DELETE CASCADE,
    user_id    uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (venue_id, user_id)
);

CREATE INDEX venue_managers_user_idx ON venue_managers (user_id);

ALTER TABLE shows
    ADD COLUMN is_verified_venue_show boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT shows_verified_venue_check CHECK (
        NOT is_verified_venue_show
        OR (venue_id IS NOT NULL AND visibility = 'public' AND location_exact IS NULL)
    );

-- Verified venue shows are public and at the venue's public location, so count them in
-- tiles.venues alongside listed shows. Other user-created shows stay out of tiles.
CREATE OR REPLACE FUNCTION tiles.venues(z integer, x integer, y integer, query_params json)
    RETURNS bytea
    LANGUAGE plpgsql
    STABLE
    PARALLEL SAFE
    SECURITY DEFINER
    SET search_path = pg_catalog, public
    SET timezone = 'UTC'
AS $$
DECLARE
    instant_pattern constant text := '^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}(:?\d{2})?)$';
    date_pattern constant text := '^\d{4}-\d{2}-\d{2}$';
    from_value text;
    to_value text;
    genre_value text;
    has_shows_value text;
    from_at timestamptz := now();
    from_date date;
    to_at timestamptz;
    to_date date;
    genres text[];
    only_with_shows boolean := true;
    tile_envelope geometry;
    tile_bounds geometry;
    tile bytea;
BEGIN
    IF z IS NULL OR z < 10 OR z > 30 OR x < 0 OR y < 0 OR x >= 2 ^ z OR y >= 2 ^ z THEN
        RETURN ''::bytea;
    END IF;
    IF json_typeof(query_params) = 'object' THEN
        IF json_typeof(query_params -> 'from') = 'string' THEN
            from_value := btrim(query_params ->> 'from');
        END IF;
        IF json_typeof(query_params -> 'to') = 'string' THEN
            to_value := btrim(query_params ->> 'to');
        END IF;
        IF json_typeof(query_params -> 'genre') = 'string' THEN
            genre_value := query_params ->> 'genre';
        END IF;
        IF json_typeof(query_params -> 'has_shows') IN ('string', 'boolean') THEN
            has_shows_value := lower(btrim(query_params ->> 'has_shows'));
        END IF;
    END IF;

    IF from_value ~ date_pattern AND pg_input_is_valid(from_value, 'date') THEN
        from_date := from_value::date;
    ELSIF from_value ~ instant_pattern AND pg_input_is_valid(from_value, 'timestamptz') THEN
        from_at := from_value::timestamptz;
    END IF;
    IF to_value ~ date_pattern AND pg_input_is_valid(to_value, 'date') THEN
        to_date := to_value::date;
    ELSIF to_value ~ instant_pattern AND pg_input_is_valid(to_value, 'timestamptz') THEN
        to_at := to_value::timestamptz;
    END IF;
    SELECT array_agg(DISTINCT lower(btrim(g))) INTO genres
    FROM unnest(string_to_array(genre_value, ',')) AS g
    WHERE btrim(g) <> '';
    IF has_shows_value IN ('false', '0', 'no') THEN
        only_with_shows := false;
    END IF;

    tile_envelope := ST_TileEnvelope(z, x, y);
    tile_bounds := ST_Transform(ST_TileEnvelope(z, x, y, margin => 64.0 / 4096), 4326);

    SELECT ST_AsMVT(t, 'venues', 4096, 'geom') INTO tile
    FROM (
        SELECT v.id::text AS id,
               v.name,
               count(s.id)::integer AS upcoming_show_count,
               to_json(min(s.starts_at)) #>> '{}' AS next_show_at,
               ST_AsMVTGeom(ST_Transform(v.location::geometry, 3857), tile_envelope, 4096, 64, true) AS geom
        FROM venues v
        LEFT JOIN shows s
            ON s.venue_id = v.id
            AND (s.source <> 'user' OR s.is_verified_venue_show)
            AND s.status <> 'cancelled'
            AND CASE
                    WHEN from_date IS NOT NULL THEN s.local_date >= from_date
                    ELSE s.starts_at >= from_at
                        OR (s.time_tba AND s.local_date >= (from_at AT TIME ZONE s.timezone)::date)
                END
            AND CASE
                    WHEN to_date IS NOT NULL THEN s.local_date <= to_date
                    WHEN to_at IS NOT NULL THEN s.starts_at <= to_at
                    WHEN from_date IS NOT NULL THEN s.local_date <= from_date + 30
                    ELSE s.local_date <= (from_at AT TIME ZONE s.timezone)::date + 30
                END
            AND (genres IS NULL OR lower(s.genre) = ANY (genres))
        WHERE v.location::geometry && tile_bounds
        GROUP BY v.id
        HAVING NOT only_with_shows OR count(s.id) > 0
    ) AS t
    WHERE t.geom IS NOT NULL;
    RETURN coalesce(tile, ''::bytea);
END
$$;

-- User-created shows (events module, P3-6). They live in `shows` with source = 'user' and a
-- host, either at a known venue (venue_id, public location) or at a private location: an exact
-- point the host gave plus a jittered public point (ADR-0008). Only the public point may leave
-- the core API, except to the host or a viewer the host allows (reveal_exact_to).

ALTER TABLE shows
    ALTER COLUMN venue_id DROP NOT NULL,
    ADD COLUMN host_user_id       uuid REFERENCES users (id) ON DELETE CASCADE,
    ADD COLUMN description        text,
    ADD COLUMN ends_at            timestamptz,
    ADD COLUMN location_exact     geography(Point, 4326),
    ADD COLUMN location_public    geography(Point, 4326),
    ADD COLUMN visibility         text NOT NULL DEFAULT 'public',
    ADD COLUMN reveal_exact_to    text NOT NULL DEFAULT 'nobody',
    ADD COLUMN waiver_version     text,
    ADD COLUMN waiver_accepted_at timestamptz,
    ADD CONSTRAINT shows_visibility_check CHECK (visibility IN ('public', 'friends')),
    ADD CONSTRAINT shows_reveal_exact_to_check CHECK (reveal_exact_to IN ('nobody', 'friends', 'everyone')),
    ADD CONSTRAINT shows_ends_after_start CHECK (ends_at IS NULL OR ends_at > starts_at),
    ADD CONSTRAINT shows_ticketmaster_venue CHECK (source <> 'ticketmaster' OR venue_id IS NOT NULL),
    -- Both points or neither.
    ADD CONSTRAINT shows_location_pair CHECK ((location_exact IS NULL) = (location_public IS NULL)),
    -- A user show has a host and exactly one of a venue or a private location.
    ADD CONSTRAINT shows_user_host_and_place CHECK (
        source <> 'user'
        OR (host_user_id IS NOT NULL AND (venue_id IS NOT NULL) <> (location_exact IS NOT NULL))
    ),
    ADD CONSTRAINT shows_private_location_waiver CHECK (
        location_exact IS NULL OR (waiver_version IS NOT NULL AND waiver_accepted_at IS NOT NULL)
    );

CREATE INDEX shows_location_exact_idx ON shows USING gist (location_exact);
CREATE INDEX shows_location_public_idx ON shows USING gist (location_public);
CREATE INDEX shows_host_user_id_idx ON shows (host_user_id, starts_at);

-- Tiles are public and never include user-created shows (ADR-0008, P3-0): count only the
-- others. Same function as V7 plus the source filter; grants and comment are kept.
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
            AND s.source <> 'user'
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

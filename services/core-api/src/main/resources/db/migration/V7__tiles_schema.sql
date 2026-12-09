-- Map data layers that Martin serves as vector tiles (ADR-0004). Tiles are public, so the
-- database enforces what Martin can see: everything it serves lives in the tiles schema
-- as SECURITY DEFINER functions, and the tiles_reader role it logs in as can execute those
-- functions and read no table. See docs/conventions/database.md ("Map tiles").
--
-- Each function is a Martin function source: (z, x, y, query_params json) -> bytea (MVT).
-- query_params values are read leniently: a missing, non-string or malformed value is ignored,
-- never an error.
-- Below the documented min zoom (and for impossible z/x/y) a function returns an empty tile.

CREATE SCHEMA tiles;
REVOKE ALL ON SCHEMA tiles FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA tiles REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

-- Venues with their non-cancelled shows in a window.
--   query_params (all optional):
--     from, to   ISO-8601 instant with offset, or a date matched against each show's local date.
--                Default from: now. Default to: 30 days after from's date. Inclusive. An instant
--                from keeps TBA shows for all of their local date (P2-0).
--     genre      comma-separated, case-insensitive.
--     has_shows  default true: only venues with a show in the window; false: every venue.
--   Properties: id, name, upcoming_show_count (shows in the window), next_show_at (first one).
--   Zoom: 10 to 16 (data is overzoomed above 16).
CREATE FUNCTION tiles.venues(z integer, x integer, y integer, query_params json)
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

-- Places (studios, rehearsal spaces, record and instrument stores).
--   query_params (optional): category, comma-separated; unknown categories are ignored.
--   Properties: id, name, category.
--   Zoom: 10 to 16 (data is overzoomed above 16).
CREATE FUNCTION tiles.places(z integer, x integer, y integer, query_params json)
    RETURNS bytea
    LANGUAGE plpgsql
    STABLE
    PARALLEL SAFE
    SECURITY DEFINER
    SET search_path = pg_catalog, public
AS $$
DECLARE
    category_value text;
    categories text[];
    tile_envelope geometry;
    tile_bounds geometry;
    tile bytea;
BEGIN
    IF z IS NULL OR z < 10 OR z > 30 OR x < 0 OR y < 0 OR x >= 2 ^ z OR y >= 2 ^ z THEN
        RETURN ''::bytea;
    END IF;
    IF json_typeof(query_params) = 'object' AND json_typeof(query_params -> 'category') = 'string' THEN
        category_value := query_params ->> 'category';
    END IF;
    SELECT array_agg(DISTINCT c) INTO categories
    FROM unnest(string_to_array(lower(category_value), ',')) AS raw(value),
         LATERAL btrim(raw.value) AS c
    WHERE c IN ('recording_studio', 'rehearsal_space', 'record_store', 'instrument_store');

    tile_envelope := ST_TileEnvelope(z, x, y);
    tile_bounds := ST_Transform(ST_TileEnvelope(z, x, y, margin => 64.0 / 4096), 4326);

    SELECT ST_AsMVT(t, 'places', 4096, 'geom') INTO tile
    FROM (
        SELECT p.id::text AS id,
               p.name,
               p.category,
               ST_AsMVTGeom(ST_Transform(p.location::geometry, 3857), tile_envelope, 4096, 64, true) AS geom
        FROM places p
        WHERE p.location::geometry && tile_bounds
          AND (categories IS NULL OR p.category = ANY (categories))
    ) AS t
    WHERE t.geom IS NOT NULL;
    RETURN coalesce(tile, ''::bytea);
END
$$;

-- Neighborhood boundaries, simplified to about one tile pixel at each zoom.
--   query_params: none.
--   Properties: id, slug, name.
--   Zoom: 8 to 16 (data is overzoomed above 16).
CREATE FUNCTION tiles.neighborhoods(z integer, x integer, y integer, query_params json)
    RETURNS bytea
    LANGUAGE plpgsql
    STABLE
    PARALLEL SAFE
    SECURITY DEFINER
    SET search_path = pg_catalog, public
AS $$
DECLARE
    tile_envelope geometry;
    tile_bounds geometry;
    tolerance double precision;
    tile bytea;
BEGIN
    IF z IS NULL OR z < 8 OR z > 30 OR x < 0 OR y < 0 OR x >= 2 ^ z OR y >= 2 ^ z THEN
        RETURN ''::bytea;
    END IF;
    tile_envelope := ST_TileEnvelope(z, x, y);
    tile_bounds := ST_Transform(ST_TileEnvelope(z, x, y, margin => 64.0 / 4096), 4326);
    tolerance := (ST_XMax(tile_envelope) - ST_XMin(tile_envelope)) / 4096;

    SELECT ST_AsMVT(t, 'neighborhoods', 4096, 'geom') INTO tile
    FROM (
        SELECT n.id::text AS id,
               n.slug,
               n.name,
               ST_AsMVTGeom(
                   ST_SimplifyPreserveTopology(ST_Transform(n.boundary, 3857), tolerance),
                   tile_envelope, 4096, 64, true
               ) AS geom
        FROM neighborhoods n
        WHERE n.boundary && tile_bounds
    ) AS t
    WHERE t.geom IS NOT NULL;
    RETURN coalesce(tile, ''::bytea);
END
$$;

-- Martin merges a function's JSON comment into its TileJSON.
COMMENT ON FUNCTION tiles.venues(integer, integer, integer, json) IS
    '{"description": "Live music venues with their non-cancelled shows in a window (query params: from, to, genre, has_shows)", "minzoom": 10, "maxzoom": 16, "vector_layers": [{"id": "venues", "fields": {"id": "String", "name": "String", "upcoming_show_count": "Number", "next_show_at": "String"}}]}';
COMMENT ON FUNCTION tiles.places(integer, integer, integer, json) IS
    '{"description": "Recording studios, rehearsal spaces, record stores and instrument stores (query param: category)", "minzoom": 10, "maxzoom": 16, "attribution": "© OpenStreetMap contributors, Overture Maps Foundation", "vector_layers": [{"id": "places", "fields": {"id": "String", "name": "String", "category": "String"}}]}';
COMMENT ON FUNCTION tiles.neighborhoods(integer, integer, integer, json) IS
    '{"description": "Neighborhood boundaries", "minzoom": 8, "maxzoom": 16, "attribution": "City of Chicago", "vector_layers": [{"id": "neighborhoods", "fields": {"id": "String", "slug": "String", "name": "String"}}]}';

-- The role Martin logs in as. Roles are cluster-wide, so an existing one gets the current
-- password instead of failing. The password comes from TILES_DB_PASSWORD through the Flyway
-- placeholder (Flyway doesn't replace placeholders inside dollar quotes, hence the setting,
-- and the password can't contain a single quote). Changing it later needs ALTER ROLE (or
-- `task reset`), since this runs once.
SELECT set_config('audionekt.tiles_db_password', '${tiles_db_password}', true);

DO $$
DECLARE
    password constant text := current_setting('audionekt.tiles_db_password');
BEGIN
    IF password = '' THEN
        RAISE EXCEPTION 'TILES_DB_PASSWORD must not be empty';
    END IF;
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'tiles_reader') THEN
        EXECUTE format('ALTER ROLE tiles_reader LOGIN PASSWORD %L', password);
    ELSE
        EXECUTE format('CREATE ROLE tiles_reader LOGIN PASSWORD %L', password);
    END IF;
END
$$;

SELECT set_config('audionekt.tiles_db_password', '', true);

GRANT USAGE ON SCHEMA tiles TO tiles_reader;
REVOKE ALL ON FUNCTION tiles.venues(integer, integer, integer, json) FROM PUBLIC;
REVOKE ALL ON FUNCTION tiles.places(integer, integer, integer, json) FROM PUBLIC;
REVOKE ALL ON FUNCTION tiles.neighborhoods(integer, integer, integer, json) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tiles.venues(integer, integer, integer, json) TO tiles_reader;
GRANT EXECUTE ON FUNCTION tiles.places(integer, integer, integer, json) TO tiles_reader;
GRANT EXECUTE ON FUNCTION tiles.neighborhoods(integer, integer, integer, json) TO tiles_reader;

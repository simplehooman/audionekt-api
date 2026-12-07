-- Metros and their neighborhoods (places module). Points are geography; areas are geometry
-- (docs/conventions/database.md).

CREATE TABLE metros (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    slug       text NOT NULL UNIQUE,
    name       text NOT NULL,
    timezone   text NOT NULL,
    center     geography(Point, 4326) NOT NULL,
    bounds     geometry(Polygon, 4326) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT metros_slug_format CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$')
);

CREATE INDEX metros_center_idx ON metros USING gist (center);
CREATE INDEX metros_bounds_idx ON metros USING gist (bounds);

-- Chicago: center at the Loop (41.8781, -87.6298). Bounds are the bounding box of Cook and
-- the collar counties (DuPage, Kane, Lake, McHenry, Will): west at the McHenry/Kane county
-- line (-88.71), east past the Indiana state line and the Lake Michigan shore (-87.50),
-- south at Will County's southern edge (41.19), north at the Wisconsin state line (42.50).
INSERT INTO metros (slug, name, timezone, center, bounds)
VALUES (
    'chicago',
    'Chicago',
    'America/Chicago',
    ST_GeogFromText('SRID=4326;POINT(-87.6298 41.8781)'),
    ST_MakeEnvelope(-88.71, 41.19, -87.50, 42.50, 4326)
);

-- Loaded by ingestion (City of Chicago community areas for Chicago), not by migrations.
CREATE TABLE neighborhoods (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    metro_id   uuid NOT NULL REFERENCES metros (id),
    slug       text NOT NULL,
    name       text NOT NULL,
    source     text NOT NULL,
    boundary   geometry(MultiPolygon, 4326) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT neighborhoods_metro_slug_key UNIQUE (metro_id, slug),
    CONSTRAINT neighborhoods_slug_format CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$')
);

CREATE INDEX neighborhoods_boundary_idx ON neighborhoods USING gist (boundary);

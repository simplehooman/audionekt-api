-- Runs once, on first start with an empty volume, like the postgis/postgis image.
-- Schema changes beyond this belong in core-api's Flyway migrations.
CREATE EXTENSION IF NOT EXISTS postgis;

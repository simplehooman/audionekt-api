-- Bbox and neighborhood filters compare points as geometry (planar lat/lng boxes), which the
-- geography indexes from V3/V4 can't serve.
CREATE INDEX venues_location_geometry_idx ON venues USING gist ((location::geometry));
CREATE INDEX places_location_geometry_idx ON places USING gist ((location::geometry));

package source

import (
	"context"
	"fmt"
	"os"
	"strings"
	"time"
)

// Metro is the metros row a sync runs for.
type Metro struct {
	// ID is the metro UUID in Postgres.
	ID string
	// Slug is the URL-safe metro identifier (for example, "chicago").
	Slug string
	// Timezone is the loaded IANA location for local-date calculations.
	Timezone *time.Location
	// CenterLat and CenterLon are the metro center coordinates in WGS 84 degrees.
	CenterLat, CenterLon float64
	// MinLat, MinLon, MaxLat, and MaxLon define the metro bounding box in WGS 84 degrees.
	MinLat, MinLon, MaxLat, MaxLon float64
	// RadiusMeters is the distance from the center to the farthest corner of the
	// bounds, so a circle with this radius covers the whole metro.
	RadiusMeters float64
}

// MetroSlug is the metro to sync, from INGEST_METRO (default chicago).
func MetroSlug() string {
	if s := strings.TrimSpace(os.Getenv("INGEST_METRO")); s != "" {
		return s
	}
	return "chicago"
}

// LoadMetro reads a metro by slug.
func LoadMetro(ctx context.Context, deps Deps, slug string) (Metro, error) {
	m := Metro{Slug: slug}
	var tz string
	err := deps.DB.QueryRow(ctx, `
		SELECT id, timezone, ST_Y(center::geometry), ST_X(center::geometry),
		       ST_YMin(bounds), ST_XMin(bounds), ST_YMax(bounds), ST_XMax(bounds),
		       (SELECT max(ST_Distance(center, (dp).geom::geography)) FROM ST_DumpPoints(bounds) AS dp)
		FROM metros WHERE slug = $1`, slug,
	).Scan(&m.ID, &tz, &m.CenterLat, &m.CenterLon, &m.MinLat, &m.MinLon, &m.MaxLat, &m.MaxLon, &m.RadiusMeters)
	if err != nil {
		return Metro{}, fmt.Errorf("load metro %q: %w", slug, err)
	}
	if m.Timezone, err = time.LoadLocation(tz); err != nil {
		return Metro{}, fmt.Errorf("metro %q timezone: %w", slug, err)
	}
	return m, nil
}

// Contains reports whether a point is inside the metro's bounding box.
func (m Metro) Contains(lat, lon float64) bool {
	return lat >= m.MinLat && lat <= m.MaxLat && lon >= m.MinLon && lon <= m.MaxLon
}

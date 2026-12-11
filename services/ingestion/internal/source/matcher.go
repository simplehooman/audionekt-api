package source

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// PlaceRecord is one source's description of a place (an OSM element, an Overture
// place), before it is matched to a places row.
type PlaceRecord struct {
	// Source and SourceID identify the upstream provider and its stable record id.
	Source, SourceID string
	// Name and Category are the place's display name and normalized music-place category.
	Name, Category string
	// Lat and Lon are the place coordinates in WGS 84 degrees.
	Lat, Lon float64
	// Line1, Line2, and City hold optional street address and locality fields.
	Line1, Line2, City *string
	// State and PostalCode hold optional region and postal code fields.
	State, PostalCode *string
	// Country holds the optional ISO country code or name.
	Country *string
	// Website and Phone hold optional contact details.
	Website, Phone *string
	// License and Attribution record required open-data attribution for this source.
	License, Attribution string
	// Raw preserves the upstream JSON payload for auditing and debugging.
	Raw json.RawMessage
}

// MatchConfig decides when two records are the same place: same category, within
// RadiusMeters, and pg_trgm name similarity of at least MinSimilarity.
type MatchConfig struct {
	// RadiusMeters is the maximum geographic distance between matching places.
	RadiusMeters float64
	// MinSimilarity is the minimum pg_trgm name similarity score in [0, 1].
	MinSimilarity float64
}

// MatchConfigFromEnv reads INGEST_MATCH_RADIUS_M (default 75) and
// INGEST_MATCH_MIN_SIMILARITY (default 0.6).
func MatchConfigFromEnv() (MatchConfig, error) {
	f := func(key string, def, lo, hi float64) (float64, error) {
		v := strings.TrimSpace(os.Getenv(key))
		if v == "" {
			return def, nil
		}
		n, err := strconv.ParseFloat(v, 64)
		if err != nil || n < lo || n > hi {
			return 0, fmt.Errorf("%s: want a number in [%g, %g], got %q", key, lo, hi, v)
		}
		return n, nil
	}
	radius, err := f("INGEST_MATCH_RADIUS_M", 75, 0, 10_000)
	if err != nil {
		return MatchConfig{}, err
	}
	sim, err := f("INGEST_MATCH_MIN_SIMILARITY", 0.6, 0, 1)
	if err != nil {
		return MatchConfig{}, err
	}
	return MatchConfig{RadiusMeters: radius, MinSimilarity: sim}, nil
}

// PlaceOutcome says what UpsertPlace did.
type PlaceOutcome struct {
	// PlaceID is the UUID of the matched or newly inserted place row.
	PlaceID string
	// Result is about the place_sources row: inserted, updated or unchanged.
	Result upsertResult
	// NewPlace is true when no existing place matched and one was created.
	NewPlace bool
}

// UpsertPlace stores one source record. A record already in place_sources keeps its
// place (re-runs re-link to the same place). A new record links to the best matching
// place, or creates one. Place columns follow the record when it is the place's only
// source; otherwise the record only fills columns that are still empty. Users own some
// places (core API, P3-9): a place created from a user submission is never modified,
// and a claimed place keeps the fields its managers edit (website, phone, address lines).
func UpsertPlace(ctx context.Context, tx pgx.Tx, metroID string, r PlaceRecord, cfg MatchConfig, syncedAt time.Time) (PlaceOutcome, error) {
	var out PlaceOutcome
	err := tx.QueryRow(ctx,
		`SELECT place_id FROM place_sources WHERE source = $1 AND source_id = $2`, r.Source, r.SourceID,
	).Scan(&out.PlaceID)
	switch {
	case err == nil:
	case errors.Is(err, pgx.ErrNoRows):
		if out.PlaceID, err = matchPlace(ctx, tx, metroID, r, cfg); err != nil {
			return out, err
		}
		if out.PlaceID == "" {
			out.NewPlace = true
			if err := tx.QueryRow(ctx, `
				INSERT INTO places (name, category, address_line1, address_line2, city, state, postal_code, country,
				                    location, metro_id, website, phone)
				VALUES ($1, $2, $3, $4, $5, $6, $7, $8, ST_SetSRID(ST_MakePoint($9, $10), 4326)::geography, $11, $12, $13)
				RETURNING id`,
				r.Name, r.Category, r.Line1, r.Line2, r.City, r.State, r.PostalCode, r.Country, r.Lon, r.Lat,
				metroID, r.Website, r.Phone,
			).Scan(&out.PlaceID); err != nil {
				return out, fmt.Errorf("insert place: %w", err)
			}
		}
	default:
		return out, err
	}

	var inserted, changed bool
	if err := tx.QueryRow(ctx, `
		INSERT INTO place_sources (place_id, source, source_id, license, attribution, raw, last_synced_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7)
		ON CONFLICT (source, source_id) DO UPDATE SET
		    license = EXCLUDED.license, attribution = EXCLUDED.attribution, raw = EXCLUDED.raw,
		    last_synced_at = EXCLUDED.last_synced_at,
		    updated_at = CASE WHEN (place_sources.license, place_sources.attribution, place_sources.raw)
		                      IS DISTINCT FROM (EXCLUDED.license, EXCLUDED.attribution, EXCLUDED.raw)
		                 THEN now() ELSE place_sources.updated_at END
		RETURNING xmax = 0, updated_at = now()`,
		out.PlaceID, r.Source, r.SourceID, r.License, r.Attribution, []byte(r.Raw), syncedAt,
	).Scan(&inserted, &changed); err != nil {
		return out, fmt.Errorf("upsert place_sources: %w", err)
	}
	out.Result = result(inserted, changed)

	if !out.NewPlace {
		placeChanged, err := refreshPlace(ctx, tx, out.PlaceID, r)
		if err != nil {
			return out, err
		}
		if placeChanged && out.Result == resultUnchanged {
			out.Result = resultUpdated
		}
	}
	return out, nil
}

// matchPlace returns the best existing place for r, or "" if none qualifies.
func matchPlace(ctx context.Context, tx pgx.Tx, metroID string, r PlaceRecord, cfg MatchConfig) (string, error) {
	var id string
	err := tx.QueryRow(ctx, `
		WITH candidate AS (SELECT ST_SetSRID(ST_MakePoint($3, $4), 4326)::geography AS pt)
		SELECT p.id
		FROM places p, candidate c
		WHERE p.metro_id = $1 AND p.category = $2
		  AND ST_DWithin(p.location, c.pt, $5)
		  AND similarity(p.name, $6) >= $7
		ORDER BY similarity(p.name, $6) DESC, ST_Distance(p.location, c.pt), p.id
		LIMIT 1`,
		metroID, r.Category, r.Lon, r.Lat, cfg.RadiusMeters, r.Name, cfg.MinSimilarity,
	).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", nil
	}
	return id, err
}

// refreshPlace applies r to an existing place and reports whether a column changed.
func refreshPlace(ctx context.Context, tx pgx.Tx, placeID string, r PlaceRecord) (bool, error) {
	tag, err := tx.Exec(ctx, `
		WITH next AS (
		    SELECT p.id,
		           (SELECT count(*) FROM place_sources s WHERE s.place_id = p.id) = 1 AS sole,
		           p.claimed_at IS NOT NULL AS claimed,
		           $2::text AS name, $3::text AS line1, $4::text AS line2, $5::text AS city, $6::text AS state,
		           $7::text AS postal_code, $8::text AS country, $9::text AS website, $10::text AS phone,
		           ST_SetSRID(ST_MakePoint($11, $12), 4326)::geography AS location
		    FROM places p
		    WHERE p.id = $1
		      AND NOT EXISTS (SELECT 1 FROM place_sources s WHERE s.place_id = p.id AND s.source = 'user')
		), merged AS (
		    SELECT n.id,
		           CASE WHEN n.sole THEN n.name ELSE p.name END AS name,
		           CASE WHEN n.claimed THEN p.address_line1 WHEN n.sole THEN n.line1 ELSE coalesce(p.address_line1, n.line1) END AS line1,
		           CASE WHEN n.claimed THEN p.address_line2 WHEN n.sole THEN n.line2 ELSE coalesce(p.address_line2, n.line2) END AS line2,
		           CASE WHEN n.sole THEN n.city ELSE coalesce(p.city, n.city) END AS city,
		           CASE WHEN n.sole THEN n.state ELSE coalesce(p.state, n.state) END AS state,
		           CASE WHEN n.sole THEN n.postal_code ELSE coalesce(p.postal_code, n.postal_code) END AS postal_code,
		           CASE WHEN n.sole THEN n.country ELSE coalesce(p.country, n.country) END AS country,
		           CASE WHEN n.claimed THEN p.website WHEN n.sole THEN n.website ELSE coalesce(p.website, n.website) END AS website,
		           CASE WHEN n.claimed THEN p.phone WHEN n.sole THEN n.phone ELSE coalesce(p.phone, n.phone) END AS phone,
		           CASE WHEN n.sole THEN n.location ELSE p.location END AS location
		    FROM next n JOIN places p ON p.id = n.id
		)
		UPDATE places p SET
		    name = m.name, address_line1 = m.line1, address_line2 = m.line2, city = m.city, state = m.state,
		    postal_code = m.postal_code, country = m.country, website = m.website, phone = m.phone,
		    location = m.location, updated_at = now()
		FROM merged m
		WHERE p.id = m.id
		  AND (p.name, p.address_line1, p.address_line2, p.city, p.state, p.postal_code, p.country,
		       p.website, p.phone, p.location::text)
		      IS DISTINCT FROM
		      (m.name, m.line1, m.line2, m.city, m.state, m.postal_code, m.country, m.website, m.phone, m.location::text)`,
		placeID, r.Name, r.Line1, r.Line2, r.City, r.State, r.PostalCode, r.Country, r.Website, r.Phone, r.Lon, r.Lat,
	)
	if err != nil {
		return false, fmt.Errorf("refresh place: %w", err)
	}
	return tag.RowsAffected() > 0, nil
}

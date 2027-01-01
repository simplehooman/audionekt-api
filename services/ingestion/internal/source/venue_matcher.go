package source

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
)

// VenueRecord is one source's description of a music venue (an OSM element or an
// Overture place), before it is matched to a venues row.
type VenueRecord struct {
	// Source and SourceID identify the upstream provider and its stable record id.
	Source, SourceID string
	// Name is the venue's display name.
	Name string
	// Lat and Lon are the venue coordinates in WGS 84 degrees.
	Lat, Lon float64
	// Line1, Line2, and City hold optional street address and locality fields.
	Line1, Line2, City *string
	// State and PostalCode hold optional region and postal code fields.
	State, PostalCode *string
	// Country holds the optional ISO country code or name.
	Country *string
	// URL holds an optional website URL for the venue.
	URL *string
	// License and Attribution record required open-data attribution for this source.
	License, Attribution string
	// Raw preserves the upstream JSON payload for auditing and debugging.
	Raw json.RawMessage
}

// VenueOutcome says what UpsertVenue did.
type VenueOutcome struct {
	// VenueID is the UUID of the matched or newly inserted venue row.
	VenueID string
	// Result is about the venue_sources row: inserted, updated or unchanged.
	Result upsertResult
	// NewVenue is true when no existing venue matched and one was created.
	NewVenue bool
}

// UpsertVenue stores one venue source record. A record already in venue_sources keeps
// its venue (re-runs re-link to the same venue). A new record links to the best matching
// existing venue in the same metro (including Ticketmaster venues), or creates a new one.
// Fields on a venue that has Ticketmaster data, is user-created, or has been claimed
// (venues.claimed_at IS NOT NULL) are never overwritten.
func UpsertVenue(ctx context.Context, tx pgx.Tx, metroID string, r VenueRecord, cfg MatchConfig, syncedAt time.Time) (VenueOutcome, error) {
	var out VenueOutcome
	err := tx.QueryRow(ctx,
		`SELECT venue_id FROM venue_sources WHERE source = $1 AND source_id = $2`, r.Source, r.SourceID,
	).Scan(&out.VenueID)
	switch {
	case err == nil:
	case errors.Is(err, pgx.ErrNoRows):
		if out.VenueID, err = matchVenue(ctx, tx, metroID, r, cfg); err != nil {
			return out, err
		}
		if out.VenueID == "" {
			out.NewVenue = true
			if err := tx.QueryRow(ctx, `
				INSERT INTO venues (name, address_line1, address_line2, city, state, postal_code, country,
				                    location, metro_id, url, source, source_id, last_synced_at)
				VALUES ($1, $2, $3, $4, $5, $6, $7, ST_SetSRID(ST_MakePoint($8, $9), 4326)::geography,
				        $10, $11, $12, $13, $14)
				RETURNING id`,
				r.Name, r.Line1, r.Line2, r.City, r.State, r.PostalCode, r.Country, r.Lon, r.Lat,
				metroID, r.URL, r.Source, r.SourceID, syncedAt,
			).Scan(&out.VenueID); err != nil {
				return out, fmt.Errorf("insert venue: %w", err)
			}
		}
	default:
		return out, err
	}

	var inserted, changed bool
	if err := tx.QueryRow(ctx, `
		INSERT INTO venue_sources (venue_id, source, source_id, license, attribution, raw, last_synced_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7)
		ON CONFLICT (source, source_id) DO UPDATE SET
		    license = EXCLUDED.license, attribution = EXCLUDED.attribution, raw = EXCLUDED.raw,
		    last_synced_at = EXCLUDED.last_synced_at,
		    updated_at = CASE WHEN (venue_sources.license, venue_sources.attribution, venue_sources.raw)
		                      IS DISTINCT FROM (EXCLUDED.license, EXCLUDED.attribution, EXCLUDED.raw)
		                 THEN now() ELSE venue_sources.updated_at END
		RETURNING xmax = 0, updated_at = now()`,
		out.VenueID, r.Source, r.SourceID, r.License, r.Attribution, []byte(r.Raw), syncedAt,
	).Scan(&inserted, &changed); err != nil {
		return out, fmt.Errorf("upsert venue_sources: %w", err)
	}
	out.Result = result(inserted, changed)

	if !out.NewVenue {
		venueChanged, err := refreshVenue(ctx, tx, out.VenueID, r, syncedAt)
		if err != nil {
			return out, err
		}
		if venueChanged && out.Result == resultUnchanged {
			out.Result = resultUpdated
		}
	}
	return out, nil
}

// matchVenue returns the best existing venue for r, or "" if none qualifies.
func matchVenue(ctx context.Context, tx pgx.Tx, metroID string, r VenueRecord, cfg MatchConfig) (string, error) {
	var id string
	err := tx.QueryRow(ctx, `
		WITH candidate AS (SELECT ST_SetSRID(ST_MakePoint($2, $3), 4326)::geography AS pt)
		SELECT v.id
		FROM venues v, candidate c
		WHERE v.metro_id = $1
		  AND ST_DWithin(v.location, c.pt, $4)
		  AND similarity(v.name, $5) >= $6
		ORDER BY similarity(v.name, $5) DESC, ST_Distance(v.location, c.pt), v.id
		LIMIT 1`,
		metroID, r.Lon, r.Lat, cfg.RadiusMeters, r.Name, cfg.MinSimilarity,
	).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", nil
	}
	return id, err
}

// refreshVenue applies r to an existing venue and reports whether a column changed.
// Venues that have Ticketmaster data, are user-created, or have been claimed
// (claimed_at IS NOT NULL, checked via to_jsonb so the query works both before and
// after S3 adds venues.claimed_at) are left untouched.
func refreshVenue(ctx context.Context, tx pgx.Tx, venueID string, r VenueRecord, syncedAt time.Time) (bool, error) {
	tag, err := tx.Exec(ctx, `
		WITH next AS (
		    SELECT v.id,
		           (SELECT count(*) FROM venue_sources s WHERE s.venue_id = v.id) = 1 AS sole,
		           $2::text AS name, $3::text AS line1, $4::text AS line2, $5::text AS city, $6::text AS state,
		           $7::text AS postal_code, $8::text AS country, $9::text AS url,
		           ST_SetSRID(ST_MakePoint($10, $11), 4326)::geography AS location
		    FROM venues v
		    WHERE v.id = $1
		      AND v.source NOT IN ('ticketmaster', 'user')
		      AND NOT EXISTS (SELECT 1 FROM venue_sources s WHERE s.venue_id = v.id AND s.source = 'ticketmaster')
		      AND to_jsonb(v)->>'claimed_at' IS NULL
		), merged AS (
		    SELECT n.id,
		           CASE WHEN n.sole THEN n.name ELSE v.name END AS name,
		           CASE WHEN n.sole THEN n.line1 ELSE coalesce(v.address_line1, n.line1) END AS line1,
		           CASE WHEN n.sole THEN n.line2 ELSE coalesce(v.address_line2, n.line2) END AS line2,
		           CASE WHEN n.sole THEN n.city ELSE coalesce(v.city, n.city) END AS city,
		           CASE WHEN n.sole THEN n.state ELSE coalesce(v.state, n.state) END AS state,
		           CASE WHEN n.sole THEN n.postal_code ELSE coalesce(v.postal_code, n.postal_code) END AS postal_code,
		           CASE WHEN n.sole THEN n.country ELSE coalesce(v.country, n.country) END AS country,
		           CASE WHEN n.sole THEN n.url ELSE coalesce(v.url, n.url) END AS url,
		           CASE WHEN n.sole THEN n.location ELSE v.location END AS location
		    FROM next n JOIN venues v ON v.id = n.id
		)
		UPDATE venues v SET
		    name = m.name, address_line1 = m.line1, address_line2 = m.line2, city = m.city, state = m.state,
		    postal_code = m.postal_code, country = m.country, url = m.url,
		    location = m.location, last_synced_at = $12, updated_at = now()
		FROM merged m
		WHERE v.id = m.id
		  AND (v.name, v.address_line1, v.address_line2, v.city, v.state, v.postal_code, v.country,
		       v.url, v.location::text)
		      IS DISTINCT FROM
		      (m.name, m.line1, m.line2, m.city, m.state, m.postal_code, m.country, m.url, m.location::text)`,
		venueID, r.Name, r.Line1, r.Line2, r.City, r.State, r.PostalCode, r.Country, r.URL, r.Lon, r.Lat, syncedAt,
	)
	if err != nil {
		return false, fmt.Errorf("refresh venue: %w", err)
	}
	return tag.RowsAffected() > 0, nil
}

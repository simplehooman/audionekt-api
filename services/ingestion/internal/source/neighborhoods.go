package source

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// ChicagoCommunityAreasURL is the City of Chicago "Boundaries - Community Areas"
// dataset (igwz-8jzy) as GeoJSON.
const ChicagoCommunityAreasURL = "https://data.cityofchicago.org/resource/igwz-8jzy.geojson?$limit=500"

// Neighborhoods loads neighborhood boundaries for the metro. For Chicago these are
// the 77 official community areas.
type Neighborhoods struct {
	// URL is the GeoJSON endpoint or fixture URL to fetch boundaries from.
	URL string
	// Client is the HTTP client used to download the GeoJSON dataset.
	Client *HTTPClient
	// Expected is the feature count the dataset must have; a run with any other count
	// fails without writing. 0 disables the check.
	Expected int
}

func init() { Register(neighborhoodsFromEnv{}) }

// neighborhoodsFromEnv is the registered neighborhoods source that reads config on Sync.
type neighborhoodsFromEnv struct{}

func (neighborhoodsFromEnv) Name() string { return "neighborhoods" }

func (neighborhoodsFromEnv) Sync(ctx context.Context, deps Deps) (Counts, error) {
	n, err := NeighborhoodsFromEnv()
	if err != nil {
		return Counts{}, err
	}
	return n.Sync(ctx, deps)
}

// NeighborhoodsFromEnv builds the source from INGEST_NEIGHBORHOODS_*.
func NeighborhoodsFromEnv() (*Neighborhoods, error) {
	url := strings.TrimSpace(os.Getenv("INGEST_NEIGHBORHOODS_URL"))
	expected := 0
	if url == "" && !FixtureMode() {
		if MetroSlug() != "chicago" {
			return nil, fmt.Errorf("no neighborhoods dataset for metro %q; set INGEST_NEIGHBORHOODS_URL", MetroSlug())
		}
		url, expected = ChicagoCommunityAreasURL, 77
	}
	if v := strings.TrimSpace(os.Getenv("INGEST_NEIGHBORHOODS_EXPECTED")); v != "" {
		var err error
		if expected, err = strconv.Atoi(v); err != nil || expected < 0 {
			return nil, fmt.Errorf("INGEST_NEIGHBORHOODS_EXPECTED: want a count, got %q", v)
		}
	}
	client := &HTTPClient{
		HTTP: &http.Client{Timeout: 2 * time.Minute}, Budget: 4, MaxAttempts: 4,
		BaseBackoff: 5 * time.Second, UserAgent: UserAgent,
	}
	if FixtureMode() {
		url, expected = fixturesURL+"/neighborhoods", 77
		client = &HTTPClient{HTTP: fixtureClient(FixturesDir()), MaxAttempts: 1}
	}
	return &Neighborhoods{URL: url, Expected: expected, Client: client}, nil
}

// Name implements Source.
func (*Neighborhoods) Name() string { return "neighborhoods" }

// geoJSONFeatures decodes the FeatureCollection envelope returned by neighborhood datasets.
type geoJSONFeatures struct {
	// Features lists each neighborhood feature with its metadata properties and raw geometry.
	Features []struct {
		Properties map[string]any  `json:"properties"`
		Geometry   json.RawMessage `json:"geometry"`
	} `json:"features"`
}

// Sync implements Source.
func (n *Neighborhoods) Sync(ctx context.Context, deps Deps) (Counts, error) {
	metro, err := LoadMetro(ctx, deps, MetroSlug())
	if err != nil {
		return Counts{}, err
	}
	body, err := n.Client.Do(ctx, func(ctx context.Context) (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, n.URL, nil)
		if err == nil {
			req.Header.Set("Accept", "application/geo+json, application/json")
		}
		return req, err
	})
	if err != nil {
		return Counts{}, fmt.Errorf("neighborhoods: %w", err)
	}
	var fc geoJSONFeatures
	if err := json.Unmarshal(body, &fc); err != nil {
		return Counts{}, fmt.Errorf("neighborhoods: decode: %w", err)
	}
	if n.Expected > 0 && len(fc.Features) != n.Expected {
		return Counts{}, fmt.Errorf("neighborhoods: got %d features, want %d", len(fc.Features), n.Expected)
	}

	tx, err := deps.DB.Begin(ctx)
	if err != nil {
		return Counts{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var counts Counts
	seen := map[string]bool{}
	for i, f := range fc.Features {
		name := NeighborhoodName(propString(f.Properties, "community"))
		slug := Slugify(name)
		if slug == "" {
			return Counts{}, fmt.Errorf("neighborhoods: feature %d has no community name", i)
		}
		if seen[slug] {
			return Counts{}, fmt.Errorf("neighborhoods: duplicate %q", slug)
		}
		seen[slug] = true
		res, err := upsertNeighborhood(ctx, tx, deps, metro.ID, slug, name, f.Geometry)
		if err != nil {
			return Counts{}, fmt.Errorf("neighborhoods: %s: %w", slug, err)
		}
		counts.add(res)
	}
	if err := tx.Commit(ctx); err != nil {
		return Counts{}, err
	}
	return counts, nil
}

const neighborhoodSource = "chicago-data-portal"

func upsertNeighborhood(ctx context.Context, tx pgx.Tx, deps Deps, metroID, slug, name string, geometry json.RawMessage) (upsertResult, error) {
	var gtype string
	var valid bool
	var reason string
	if err := tx.QueryRow(ctx, `
		SELECT GeometryType(g), ST_IsValid(g), ST_IsValidReason(g)
		FROM ST_GeomFromGeoJSON($1::text) AS g`, string(geometry)).Scan(&gtype, &valid, &reason); err != nil {
		return 0, fmt.Errorf("geometry: %w", err)
	}
	if gtype != "POLYGON" && gtype != "MULTIPOLYGON" {
		return 0, fmt.Errorf("geometry is %s, want a (multi)polygon", gtype)
	}
	if !valid {
		deps.Log.Warn("neighborhood geometry fixed with ST_MakeValid", "slug", slug, "reason", reason)
	}
	// ST_MakeValid can split a polygon into a collection; keep its polygonal parts.
	var inserted bool
	err := tx.QueryRow(ctx, `
		INSERT INTO neighborhoods (metro_id, slug, name, source, boundary)
		SELECT $1, $2, $3, $4, ST_Multi(ST_CollectionExtract(ST_MakeValid(ST_SetSRID(ST_GeomFromGeoJSON($5::text), 4326)), 3))
		ON CONFLICT (metro_id, slug) DO UPDATE
		   SET name = EXCLUDED.name, source = EXCLUDED.source, boundary = EXCLUDED.boundary, updated_at = now()
		 WHERE neighborhoods.name IS DISTINCT FROM EXCLUDED.name
		    OR neighborhoods.source IS DISTINCT FROM EXCLUDED.source
		    OR NOT ST_Equals(neighborhoods.boundary, EXCLUDED.boundary)
		RETURNING xmax = 0`, metroID, slug, name, neighborhoodSource, string(geometry)).Scan(&inserted)
	if errors.Is(err, pgx.ErrNoRows) {
		return resultUnchanged, nil
	}
	if err != nil {
		return 0, err
	}
	if inserted {
		return resultInserted, nil
	}
	return resultUpdated, nil
}

func propString(p map[string]any, key string) string {
	if s, ok := p[key].(string); ok {
		return strings.TrimSpace(s)
	}
	return ""
}

// The dataset spells names in capitals without punctuation.
var neighborhoodNames = map[string]string{
	"OHARE":         "O'Hare",
	"MCKINLEY PARK": "McKinley Park",
}

// NeighborhoodName turns a dataset name such as "LOGAN SQUARE" into "Logan Square".
func NeighborhoodName(raw string) string {
	raw = strings.Join(strings.Fields(raw), " ")
	if n, ok := neighborhoodNames[strings.ToUpper(raw)]; ok {
		return n
	}
	words := strings.Fields(strings.ToLower(raw))
	for i, w := range words {
		words[i] = strings.ToUpper(w[:1]) + w[1:]
	}
	return strings.Join(words, " ")
}

var nonSlug = regexp.MustCompile(`[^a-z0-9]+`)

// Slugify makes a URL slug: "O'Hare" → "ohare", "Lake View" → "lake-view".
func Slugify(name string) string {
	s := strings.ReplaceAll(strings.ToLower(name), "'", "")
	return strings.Trim(nonSlug.ReplaceAllString(s, "-"), "-")
}

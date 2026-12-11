package source

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"

	_ "github.com/duckdb/duckdb-go/v2" // registers the "duckdb" database/sql driver
)

// OvertureTaxonomy is the reviewed mapping from Overture places taxonomy categories
// (taxonomy.hierarchy) to place categories. A place takes the mapping of its most
// specific mapped hierarchy entry, so subcategories added later (for example under
// musical_instrument_store) are picked up. Parents such as books_music_and_video_store
// are not mapped because they also cover bookstores and video rental.
var OvertureTaxonomy = map[string]string{
	"vinyl_record_store":                     "record_store",
	"music_and_dvd_store":                    "record_store",
	"musical_instrument_and_pro_audio_store": "instrument_store",
	"musical_instrument_store":               "instrument_store",
	"guitar_store":                           "instrument_store",
	"piano_store":                            "instrument_store",
	"dj_equipment_store":                     "instrument_store",
	"recording_and_rehearsal_studio":         "recording_studio",
	"music_production":                       "recording_studio",
	"music_production_service":               "recording_studio",
}

// Overture does not separate recording from rehearsal studios; a studio whose name
// says "rehearsal" is a rehearsal space.
func overtureCategory(hierarchy []string, name string) string {
	for _, c := range slices.Backward(hierarchy) {
		if cat, ok := OvertureTaxonomy[c]; ok {
			if cat == "recording_studio" && strings.Contains(strings.ToLower(name), "rehears") {
				return "rehearsal_space"
			}
			return cat
		}
	}
	return ""
}

// OvertureRelease is the pinned Overture Maps release.
const OvertureRelease = "2026-11-18.0"

// Overture syncs music places inside the metro bounds from the Overture places theme
// (GeoParquet) with DuckDB, matched into places through UpsertPlace.
type Overture struct {
	// Path is a parquet path or glob DuckDB can read: s3://... or a local file.
	Path string
	// MinConfidence is the minimum Overture confidence score required to ingest a place.
	MinConfidence float64
	// Match configures deduplication against existing places.
	Match MatchConfig
	// Now returns the sync timestamp; nil defaults to time.Now.
	Now func() time.Time
}

func init() { Register(overtureFromEnv{}) }

// overtureFromEnv is the registered Overture source that reads config on Sync.
type overtureFromEnv struct{}

func (overtureFromEnv) Name() string { return "overture" }

func (overtureFromEnv) Sync(ctx context.Context, deps Deps) (Counts, error) {
	o, err := OvertureFromEnv()
	if err != nil {
		return Counts{}, err
	}
	return o.Sync(ctx, deps)
}

// OvertureFromEnv builds the source from INGEST_OVERTURE_* and INGEST_MATCH_*.
func OvertureFromEnv() (*Overture, error) {
	match, err := MatchConfigFromEnv()
	if err != nil {
		return nil, err
	}
	release := strings.TrimSpace(os.Getenv("INGEST_OVERTURE_RELEASE"))
	if release == "" {
		release = OvertureRelease
	}
	base := strings.TrimRight(strings.TrimSpace(os.Getenv("INGEST_OVERTURE_BASE_URL")), "/")
	if base == "" {
		base = "s3://overturemaps-us-west-2/release"
	}
	minConf := 0.5
	if v := strings.TrimSpace(os.Getenv("INGEST_OVERTURE_MIN_CONFIDENCE")); v != "" {
		if minConf, err = strconv.ParseFloat(v, 64); err != nil || minConf < 0 || minConf > 1 {
			return nil, fmt.Errorf("INGEST_OVERTURE_MIN_CONFIDENCE: want a number in [0, 1], got %q", v)
		}
	}
	path := base + "/" + release + "/theme=places/type=place/*.parquet"
	if FixtureMode() {
		path = filepath.Join(FixturesDir(), "overture", "places.parquet")
	}
	return &Overture{
		Path:          path,
		MinConfidence: minConf,
		Match:         match,
	}, nil
}

// Name implements Source.
func (*Overture) Name() string { return "overture" }

// overtureRow is one Overture place, only the fields we use.
type overtureRow struct {
	// ID is the Overture GERS place identifier.
	ID string `json:"id"`
	// Names holds the primary display name for the place.
	Names struct {
		Primary string `json:"primary"`
	} `json:"names"`
	// Confidence is Overture's existence confidence score in [0, 1].
	Confidence *float64 `json:"confidence"`
	// Websites lists candidate website URLs.
	Websites []string `json:"websites"`
	// Phones lists candidate phone numbers.
	Phones []string `json:"phones"`
	// OperatingStatus indicates whether the place is open or closed.
	OperatingStatus *string `json:"operating_status"`
	// Taxonomy holds Overture's primary category and category hierarchy.
	Taxonomy *struct {
		Primary   string   `json:"primary"`
		Hierarchy []string `json:"hierarchy"`
	} `json:"taxonomy"`
	// Addresses lists structured postal addresses reported by Overture.
	Addresses []struct {
		Freeform, Locality, Postcode, Region, Country string
	} `json:"addresses"`
	// Sources lists upstream datasets and licenses contributing to this row.
	Sources []struct {
		Property string `json:"property"`
		Dataset  string `json:"dataset"`
		License  string `json:"license"`
	} `json:"sources"`
	// BBox holds the place's geographic bounding box used to derive coordinates.
	BBox struct {
		XMin float64 `json:"xmin"`
		XMax float64 `json:"xmax"`
		YMin float64 `json:"ymin"`
		YMax float64 `json:"ymax"`
	} `json:"bbox"`
}

func sqlString(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }

// overtureQuery selects candidate rows as JSON. The bbox predicate lets DuckDB skip
// row groups by their statistics, so only the metro's slice of the release is read.
func overtureQuery(path string, m Metro) string {
	cats := make([]string, 0, len(OvertureTaxonomy))
	for c := range OvertureTaxonomy {
		cats = append(cats, sqlString(c))
	}
	sort.Strings(cats)
	return fmt.Sprintf(`
		SELECT to_json(p)::VARCHAR FROM (
		    SELECT id, names, confidence, websites, phones, addresses, sources,
		           operating_status, basic_category, taxonomy, bbox
		    FROM read_parquet(%s, hive_partitioning = false)
		    WHERE bbox.xmin <= %f AND bbox.xmax >= %f AND bbox.ymin <= %f AND bbox.ymax >= %f
		      AND list_has_any(taxonomy.hierarchy, [%s])
		) p`, sqlString(path), m.MaxLon, m.MinLon, m.MaxLat, m.MinLat, strings.Join(cats, ", "))
}

// Sync implements Source.
func (o *Overture) Sync(ctx context.Context, deps Deps) (Counts, error) {
	metro, err := LoadMetro(ctx, deps, MetroSlug())
	if err != nil {
		return Counts{}, err
	}
	rows, err := o.read(ctx, deps, metro)
	if err != nil {
		return Counts{}, err
	}

	now := time.Now
	if o.Now != nil {
		now = o.Now
	}
	syncedAt := now().UTC()
	tx, err := deps.DB.Begin(ctx)
	if err != nil {
		return Counts{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var counts Counts
	newPlaces := 0
	for _, raw := range rows {
		rec, reason := o.mapRow(raw)
		if reason == "" && !metro.Contains(rec.Lat, rec.Lon) {
			reason = "outside the metro"
		}
		if reason != "" {
			deps.Log.Debug("overture place skipped", "id", rec.SourceID, "reason", reason)
			counts.Skipped++
			continue
		}
		out, err := UpsertPlace(ctx, tx, metro.ID, rec, o.Match, syncedAt)
		if err != nil {
			return counts, fmt.Errorf("%s: %w", rec.SourceID, err)
		}
		counts.add(out.Result)
		if out.NewPlace {
			newPlaces++
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return Counts{}, err
	}
	deps.Log.Info("overture places", "rows", len(rows), "new_places", newPlaces, "path", o.Path)
	return counts, nil
}

func (o *Overture) read(ctx context.Context, deps Deps, metro Metro) ([]json.RawMessage, error) {
	duck, err := sql.Open("duckdb", "")
	if err != nil {
		return nil, fmt.Errorf("duckdb: %w", err)
	}
	defer func() { _ = duck.Close() }()
	// The runtime image has no writable home; keep DuckDB's extensions in a temp dir.
	setup := []string{"SET extension_directory = " + sqlString(filepath.Join(os.TempDir(), "duckdb-extensions"))}
	if strings.HasPrefix(o.Path, "s3://") {
		setup = append(setup, "INSTALL httpfs", "LOAD httpfs", "SET s3_region = 'us-west-2'")
	}
	for _, stmt := range setup {
		if _, err := duck.ExecContext(ctx, stmt); err != nil {
			return nil, fmt.Errorf("duckdb %q: %w", stmt, err)
		}
	}
	started := time.Now()
	result, err := duck.QueryContext(ctx, overtureQuery(o.Path, metro))
	if err != nil {
		return nil, fmt.Errorf("overture: read %s: %w", o.Path, err)
	}
	defer func() { _ = result.Close() }()
	var rows []json.RawMessage
	for result.Next() {
		var s string
		if err := result.Scan(&s); err != nil {
			return nil, err
		}
		rows = append(rows, json.RawMessage(s))
	}
	if err := result.Err(); err != nil {
		return nil, fmt.Errorf("overture: read %s: %w", o.Path, err)
	}
	deps.Log.Info("overture read", "rows", len(rows), "duration_ms", time.Since(started).Milliseconds())
	return rows, nil
}

// mapRow maps a row, or returns why it was skipped. SourceID is set either way.
func (o *Overture) mapRow(raw json.RawMessage) (PlaceRecord, string) {
	var r overtureRow
	if err := json.Unmarshal(raw, &r); err != nil {
		return PlaceRecord{}, "undecodable"
	}
	rec := PlaceRecord{Source: "overture", SourceID: r.ID}
	switch {
	case r.Confidence != nil && *r.Confidence < o.MinConfidence:
		return rec, "low confidence"
	case r.OperatingStatus != nil && *r.OperatingStatus == "permanently_closed":
		return rec, "permanently closed"
	case strings.TrimSpace(r.Names.Primary) == "":
		return rec, "no name"
	case r.Taxonomy == nil:
		return rec, "no taxonomy"
	}
	rec.Name = strings.TrimSpace(r.Names.Primary)
	if rec.Category = overtureCategory(r.Taxonomy.Hierarchy, rec.Name); rec.Category == "" {
		return rec, "no mapped category"
	}
	// Places are points; the bbox is their float32-rounded envelope, so its center is
	// the point to well under a meter.
	rec.Lat, rec.Lon = (r.BBox.YMin+r.BBox.YMax)/2, (r.BBox.XMin+r.BBox.XMax)/2

	if len(r.Addresses) > 0 {
		a := r.Addresses[0]
		rec.Line1, rec.City, rec.PostalCode, rec.Country = optional(a.Freeform), optional(a.Locality), optional(a.Postcode), optional(a.Country)
		// Regions are ISO 3166-2 ("US-IL"); state keeps the subdivision part.
		rec.State = optional(strings.TrimPrefix(a.Region, a.Country+"-"))
	}
	if len(r.Websites) > 0 {
		rec.Website = optional(r.Websites[0])
	}
	if len(r.Phones) > 0 {
		rec.Phone = optional(r.Phones[0])
	}

	// Licensing comes from the record-level sources (property ""), not the per-field
	// ones (confidence, operating_status).
	var licenses, datasets []string
	for _, s := range r.Sources {
		if s.Property != "" {
			continue
		}
		if s.License != "" && !slices.Contains(licenses, s.License) {
			licenses = append(licenses, s.License)
		}
		if s.Dataset != "" && !slices.Contains(datasets, s.Dataset) {
			datasets = append(datasets, s.Dataset)
		}
	}
	if len(licenses) == 0 {
		licenses = []string{"CDLA-Permissive-2.0"}
	}
	rec.License = strings.Join(licenses, " AND ")
	rec.Attribution = "© Overture Maps Foundation"
	if len(datasets) > 0 {
		rec.Attribution += " (" + strings.Join(datasets, ", ") + ")"
	}
	rec.Raw = raw
	return rec, ""
}

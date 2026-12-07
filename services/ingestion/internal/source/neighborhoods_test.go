package source

import (
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
)

func resetNeighborhoods(t *testing.T) { db.Truncate(t, "neighborhoods") }

func geojsonServer(t *testing.T, body []byte) (*httptest.Server, *atomic.Int32) {
	t.Helper()
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls.Add(1)
		w.Header().Set("Content-Type", "application/geo+json")
		_, _ = w.Write(body)
	}))
	t.Cleanup(srv.Close)
	return srv, &calls
}

func newNeighborhoods(url string, expected int) *Neighborhoods {
	return &Neighborhoods{URL: url, Expected: expected, Client: &HTTPClient{HTTP: http.DefaultClient, MaxAttempts: 1}}
}

func communityAreasFixture(t *testing.T) []byte {
	t.Helper()
	b, err := os.ReadFile("testdata/neighborhoods/community_areas.geojson")
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestNeighborhoodsLoad(t *testing.T) {
	resetNeighborhoods(t)
	srv, _ := geojsonServer(t, communityAreasFixture(t))

	counts, err := newNeighborhoods(srv.URL, 4).Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	if counts != (Counts{Inserted: 4}) {
		t.Errorf("counts = %+v", counts)
	}
	var slugs string
	if err := db.Pool.QueryRow(t.Context(), `SELECT string_agg(slug || '=' || name, ',' ORDER BY slug) FROM neighborhoods`).Scan(&slugs); err != nil {
		t.Fatal(err)
	}
	if want := "logan-square=Logan Square,lower-west-side=Lower West Side,mckinley-park=McKinley Park,ohare=O'Hare"; slugs != want {
		t.Errorf("neighborhoods = %s, want %s", slugs, want)
	}
	if n := count(t, `SELECT count(*) FROM neighborhoods WHERE ST_IsValid(boundary) AND GeometryType(boundary) = 'MULTIPOLYGON' AND source = 'chicago-data-portal'`); n != 4 {
		t.Errorf("valid multipolygons = %d", n)
	}
	if n := count(t, `SELECT ST_NumGeometries(boundary) FROM neighborhoods WHERE slug = 'ohare'`); n != 3 {
		t.Errorf("O'Hare parts = %d", n)
	}
	// Point-in-neighborhood: Logan Square's monument, and Pilsen's 18th St in Lower West Side.
	for slug, pt := range map[string][2]float64{"logan-square": {-87.7079, 41.9234}, "lower-west-side": {-87.6597, 41.8576}} {
		var got string
		if err := db.Pool.QueryRow(t.Context(), `SELECT slug FROM neighborhoods WHERE ST_Contains(boundary, ST_SetSRID(ST_MakePoint($1, $2), 4326))`, pt[0], pt[1]).Scan(&got); err != nil || got != slug {
			t.Errorf("point %v is in %q (%v), want %s", pt, got, err, slug)
		}
	}

	again, err := newNeighborhoods(srv.URL, 4).Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	if again != (Counts{Unchanged: 4}) {
		t.Errorf("rerun counts = %+v", again)
	}
}

func TestNeighborhoodsUnexpectedCountWritesNothing(t *testing.T) {
	resetNeighborhoods(t)
	srv, _ := geojsonServer(t, communityAreasFixture(t))
	_, err := newNeighborhoods(srv.URL, 77).Sync(t.Context(), testDeps())
	if err == nil || !strings.Contains(err.Error(), "got 4 features, want 77") {
		t.Fatalf("err = %v", err)
	}
	if n := count(t, `SELECT count(*) FROM neighborhoods`); n != 0 {
		t.Errorf("neighborhoods = %d", n)
	}
}

const bowtie = `{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"community":"TEST AREA"},
"geometry":{"type":"Polygon","coordinates":[[[-87.70,41.90],[-87.60,42.00],[-87.60,41.90],[-87.70,42.00],[-87.70,41.90]]]}}]}`

func TestNeighborhoodsFixesInvalidGeometry(t *testing.T) {
	resetNeighborhoods(t)
	srv, _ := geojsonServer(t, []byte(bowtie))
	if _, err := newNeighborhoods(srv.URL, 1).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	if n := count(t, `SELECT count(*) FROM neighborhoods WHERE slug = 'test-area' AND ST_IsValid(boundary) AND GeometryType(boundary) = 'MULTIPOLYGON' AND ST_NumGeometries(boundary) = 2`); n != 1 {
		t.Error("bowtie should load as a valid two-part multipolygon")
	}

	moved := strings.Replace(bowtie, "-87.60,41.90", "-87.61,41.90", 1)
	srv2, _ := geojsonServer(t, []byte(moved))
	counts, err := newNeighborhoods(srv2.URL, 1).Sync(t.Context(), testDeps())
	if err != nil || counts != (Counts{Updated: 1}) {
		t.Errorf("changed boundary: counts = %+v, err = %v", counts, err)
	}
}

func TestNeighborhoodsRejectsNonPolygons(t *testing.T) {
	resetNeighborhoods(t)
	srv, _ := geojsonServer(t, []byte(`{"features":[{"properties":{"community":"X"},"geometry":{"type":"Point","coordinates":[-87.7,41.9]}}]}`))
	if _, err := newNeighborhoods(srv.URL, 0).Sync(t.Context(), testDeps()); err == nil || !strings.Contains(err.Error(), "POINT") {
		t.Errorf("err = %v", err)
	}
}

func TestNeighborhoodNames(t *testing.T) {
	for raw, want := range map[string][2]string{
		"LOGAN SQUARE":  {"Logan Square", "logan-square"},
		"OHARE":         {"O'Hare", "ohare"},
		"MCKINLEY PARK": {"McKinley Park", "mckinley-park"},
		"lake  view":    {"Lake View", "lake-view"},
	} {
		name := NeighborhoodName(raw)
		if name != want[0] || Slugify(name) != want[1] {
			t.Errorf("%q -> %q / %q, want %v", raw, name, Slugify(name), want)
		}
	}
}

func TestNeighborhoodsFromEnv(t *testing.T) {
	t.Setenv("INGEST_MODE", "live")
	n, err := NeighborhoodsFromEnv()
	if err != nil || n.URL != ChicagoCommunityAreasURL || n.Expected != 77 {
		t.Errorf("defaults = %+v, %v", n, err)
	}
	t.Setenv("INGEST_METRO", "austin")
	if _, err := NeighborhoodsFromEnv(); err == nil {
		t.Error("expected an error for a metro without a dataset")
	}
	t.Setenv("INGEST_NEIGHBORHOODS_URL", "http://example.test/a.geojson")
	t.Setenv("INGEST_NEIGHBORHOODS_EXPECTED", "12")
	if n, err = NeighborhoodsFromEnv(); err != nil || n.Expected != 12 {
		t.Errorf("overrides = %+v, %v", n, err)
	}
}

package source

import (
	"encoding/json"
	"testing"
)

// Dusty Groove's storefront; 0.00036° of latitude is about 40 m.
const dgLat, dgLon = 41.89962, -87.68945

func upsert(t *testing.T, r PlaceRecord) PlaceOutcome {
	t.Helper()
	metro, err := LoadMetro(t.Context(), testDeps(), "chicago")
	if err != nil {
		t.Fatal(err)
	}
	tx, err := db.Pool.Begin(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(t.Context()) }()
	out, err := UpsertPlace(t.Context(), tx, metro.ID, r, MatchConfig{RadiusMeters: 75, MinSimilarity: 0.6}, tmNow())
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(t.Context()); err != nil {
		t.Fatal(err)
	}
	return out
}

func rec(source, id, name, category string, lat, lon float64) PlaceRecord {
	return PlaceRecord{
		Source: source, SourceID: id, Name: name, Category: category, Lat: lat, Lon: lon,
		License: "test", Attribution: "test", Raw: json.RawMessage(`{"id":"` + id + `"}`),
	}
}

func TestMatcher(t *testing.T) {
	resetPlaces(t)
	seed := upsert(t, rec("osm", "node/1", "Dusty Groove", "record_store", dgLat, dgLon))
	if !seed.NewPlace || seed.Result != resultInserted {
		t.Fatalf("seed = %+v", seed)
	}

	website := "https://www.dustygroove.com/"
	match := rec("overture", "ov-1", "Dusty Groove America", "record_store", dgLat+0.00036, dgLon)
	match.Website = &website
	cases := []struct {
		name     string
		r        PlaceRecord
		newPlace bool
	}{
		{"match: similar name 40 m away", match, false},
		{"near miss: same name 120 m away", rec("overture", "ov-2", "Dusty Groove", "record_store", dgLat+0.00108, dgLon), true},
		{"near miss: different name 10 m away", rec("overture", "ov-3", "Groove Records", "record_store", dgLat+0.00009, dgLon), true},
		{"different category, same spot", rec("overture", "ov-4", "Dusty Groove", "instrument_store", dgLat, dgLon), true},
	}
	for _, c := range cases {
		out := upsert(t, c.r)
		if out.NewPlace != c.newPlace || out.Result != resultInserted {
			t.Errorf("%s: outcome = %+v", c.name, out)
		}
		if !c.newPlace && out.PlaceID != seed.PlaceID {
			t.Errorf("%s: linked to %s, want %s", c.name, out.PlaceID, seed.PlaceID)
		}
	}
	if n := count(t, `SELECT count(*) FROM place_sources WHERE place_id = $1`, seed.PlaceID); n != 2 {
		t.Errorf("seed place has %d sources, want 2", n)
	}
	// The second source fills an empty column but does not rename the place.
	var name string
	var site *string
	_ = db.Pool.QueryRow(t.Context(), `SELECT name, website FROM places WHERE id = $1`, seed.PlaceID).Scan(&name, &site)
	if name != "Dusty Groove" || site == nil || *site != website {
		t.Errorf("merged place = %q %v", name, site)
	}

	// Re-running a linked record re-links it to the same place, with nothing changed.
	again := upsert(t, match)
	if again.PlaceID != seed.PlaceID || again.NewPlace || again.Result != resultUnchanged {
		t.Errorf("rerun = %+v", again)
	}
	if n := count(t, `SELECT count(*) FROM places`); n != 4 {
		t.Errorf("places = %d, want 4", n)
	}
}

func TestMatcherRerunKeepsLinkEvenIfThePlaceMoved(t *testing.T) {
	resetPlaces(t)
	first := upsert(t, rec("osm", "node/9", "Electrical Audio", "recording_studio", 41.94561, -87.69675))
	// The OSM node is moved 300 m and renamed upstream: same source record, same place,
	// and as the place's only source it updates the place.
	moved := upsert(t, rec("osm", "node/9", "Electrical Audio Studios", "recording_studio", 41.94831, -87.69675))
	if moved.PlaceID != first.PlaceID || moved.NewPlace || moved.Result != resultUpdated {
		t.Errorf("moved = %+v", moved)
	}
	var name string
	_ = db.Pool.QueryRow(t.Context(), `SELECT name FROM places WHERE id = $1`, first.PlaceID).Scan(&name)
	if name != "Electrical Audio Studios" {
		t.Errorf("name = %q", name)
	}
}

func TestMatchConfigFromEnv(t *testing.T) {
	cfg, err := MatchConfigFromEnv()
	if err != nil || cfg != (MatchConfig{RadiusMeters: 75, MinSimilarity: 0.6}) {
		t.Errorf("defaults = %+v, %v", cfg, err)
	}
	t.Setenv("INGEST_MATCH_RADIUS_M", "50")
	t.Setenv("INGEST_MATCH_MIN_SIMILARITY", "0.8")
	if cfg, err := MatchConfigFromEnv(); err != nil || cfg != (MatchConfig{RadiusMeters: 50, MinSimilarity: 0.8}) {
		t.Errorf("overrides = %+v, %v", cfg, err)
	}
	t.Setenv("INGEST_MATCH_MIN_SIMILARITY", "1.5")
	if _, err := MatchConfigFromEnv(); err == nil {
		t.Error("expected an error for similarity > 1")
	}
}

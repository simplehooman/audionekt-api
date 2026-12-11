package source

import (
	"encoding/json"
	"fmt"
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

func ptr(s string) *string { return &s }

type placeRow struct {
	Name                         string
	Line1, Line2, Website, Phone *string
	City, Description            *string
}

func (p placeRow) String() string {
	return fmt.Sprintf("%s|%s|%s|%s|%s|%s|%s", p.Name, str(p.Line1), str(p.Line2), str(p.Website), str(p.Phone), str(p.City), str(p.Description))
}

func loadPlace(t *testing.T, id string) placeRow {
	t.Helper()
	var p placeRow
	if err := db.Pool.QueryRow(t.Context(), `
		SELECT name, address_line1, address_line2, website, phone, city, description FROM places WHERE id = $1`, id,
	).Scan(&p.Name, &p.Line1, &p.Line2, &p.Website, &p.Phone, &p.City, &p.Description); err != nil {
		t.Fatal(err)
	}
	return p
}

func str(s *string) string {
	if s == nil {
		return "<nil>"
	}
	return *s
}

func TestClaimedPlaceKeepsItsManagersEdits(t *testing.T) {
	resetPlaces(t)
	r := rec("osm", "node/1", "Dusty Groove", "record_store", dgLat, dgLon)
	r.Line1, r.Line2, r.City = ptr("1120 N Ashland Ave"), ptr("Unit 1"), ptr("Chicago")
	r.Website, r.Phone = ptr("https://osm.example/"), ptr("+1 773 000 0000")
	seed := upsert(t, r)

	// Claimed (core API, P3-9); its manager edits the details and clears the phone.
	if _, err := db.Pool.Exec(t.Context(), `
		UPDATE places SET claimed_at = now(), description = 'Soul and jazz', address_line1 = '1120 N Ashland',
		    address_line2 = NULL, website = 'https://www.dustygroove.com/', phone = NULL
		WHERE id = $1`, seed.PlaceID); err != nil {
		t.Fatal(err)
	}

	// OSM changes everything upstream; its own source row still follows.
	r.Name, r.City, r.Raw = "Dusty Groove Records", ptr("Chicago IL"), json.RawMessage(`{"id":"node/1","v":2}`)
	r.Line1, r.Line2, r.Website, r.Phone = ptr("1121 N Ashland Ave"), ptr("Unit 2"), ptr("https://osm2.example/"), ptr("+1 773 111 1111")
	if out := upsert(t, r); out.PlaceID != seed.PlaceID || out.Result != resultUpdated {
		t.Errorf("resync = %+v", out)
	}
	// A second source can't fill what the manager cleared either.
	ov := rec("overture", "ov-1", "Dusty Groove", "record_store", dgLat+0.00036, dgLon)
	ov.Phone, ov.Line2 = ptr("+1 773 222 2222"), ptr("Suite 3")
	if out := upsert(t, ov); out.PlaceID != seed.PlaceID || out.NewPlace {
		t.Errorf("overture = %+v", out)
	}

	p := loadPlace(t, seed.PlaceID)
	if str(p.Line1) != "1120 N Ashland" || p.Line2 != nil || str(p.Website) != "https://www.dustygroove.com/" || p.Phone != nil ||
		str(p.Description) != "Soul and jazz" {
		t.Errorf("manager fields = %q %q %q %q %q", str(p.Line1), str(p.Line2), str(p.Website), str(p.Phone), str(p.Description))
	}
	// Fields managers can't edit still follow the sole source (up to the second source linking).
	if p.Name != "Dusty Groove Records" || str(p.City) != "Chicago IL" {
		t.Errorf("source fields = %q %q", p.Name, str(p.City))
	}
	if n := count(t, `SELECT count(*) FROM place_sources WHERE place_id = $1 AND raw->>'v' = '2'`, seed.PlaceID); n != 1 {
		t.Errorf("own source row not updated")
	}
}

func TestUserSubmittedPlaceKeepsItsFieldsAndGainsSources(t *testing.T) {
	resetPlaces(t)
	var placeID string
	if err := db.Pool.QueryRow(t.Context(), `
		WITH p AS (
		    INSERT INTO places (name, category, location, metro_id, address_line1)
		    SELECT 'Dusty Groove', 'record_store', ST_SetSRID(ST_MakePoint($2, $1), 4326)::geography, id, '1120 N Ashland'
		    FROM metros WHERE slug = 'chicago'
		    RETURNING id
		), s AS (
		    INSERT INTO place_sources (place_id, source, source_id, license, attribution, raw, last_synced_at)
		    SELECT id, 'user', gen_random_uuid()::text, 'Audionekt user submission', 'Audionekt contributors', '{}', now() FROM p
		)
		SELECT id FROM p`, dgLat, dgLon,
	).Scan(&placeID); err != nil {
		t.Fatal(err)
	}
	before := loadPlace(t, placeID)

	r := rec("osm", "node/1", "Dusty Groove America", "record_store", dgLat+0.00036, dgLon)
	r.Line1, r.City, r.Website, r.Phone = ptr("1120 N Ashland Ave"), ptr("Chicago"), ptr("https://osm.example/"), ptr("+1 773 000 0000")
	out := upsert(t, r)
	if out.PlaceID != placeID || out.NewPlace || out.Result != resultInserted {
		t.Fatalf("osm = %+v, want a new source on %s", out, placeID)
	}
	// Re-syncing a changed record updates its source row, never the place.
	r.Name, r.Raw = "Dusty Groove Inc", json.RawMessage(`{"id":"node/1","v":2}`)
	if again := upsert(t, r); again.PlaceID != placeID || again.Result != resultUpdated {
		t.Errorf("resync = %+v", again)
	}
	if after := loadPlace(t, placeID); after.String() != before.String() ||
		after.Name != "Dusty Groove" || after.Website != nil || after.City != nil {
		t.Errorf("user place changed: %q %q %q", after.Name, str(after.Website), str(after.City))
	}
	if n := count(t, `SELECT count(*) FROM place_sources WHERE place_id = $1`, placeID); n != 2 {
		t.Errorf("sources = %d, want 2", n)
	}
	if n := count(t, `SELECT count(*) FROM places`); n != 1 {
		t.Errorf("places = %d, want 1", n)
	}
}

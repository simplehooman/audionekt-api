package source

import (
	"encoding/json"
	"testing"
)

// Empty Bottle's coordinates; 0.00036° of latitude is about 40 m.
const ebLat, ebLon = 41.90030, -87.68680

func resetVenues(t *testing.T) { db.Truncate(t, "shows", "venue_sources", "venues") }

func upsertVenue(t *testing.T, r VenueRecord) VenueOutcome {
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
	out, err := UpsertVenue(t.Context(), tx, metro.ID, r, MatchConfig{RadiusMeters: 75, MinSimilarity: 0.6}, tmNow())
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(t.Context()); err != nil {
		t.Fatal(err)
	}
	return out
}

func venueRec(source, id, name string, lat, lon float64) VenueRecord {
	return VenueRecord{
		Source: source, SourceID: id, Name: name, Lat: lat, Lon: lon,
		License: "ODbL-1.0", Attribution: "© OpenStreetMap contributors",
		Raw: json.RawMessage(`{"id":"` + id + `"}`),
	}
}

func TestVenueMatcher(t *testing.T) {
	resetVenues(t)
	seed := upsertVenue(t, venueRec("osm", "node/101", "Kingston Mines", 41.92860, -87.64900))
	if !seed.NewVenue || seed.Result != resultInserted {
		t.Fatalf("seed = %+v", seed)
	}

	site := "https://kingstonmines.com/"
	match := venueRec("overture", "ov-km", "Kingston Mines Blues", 41.92860+0.00036, -87.64900)
	match.License = "CDLA-Permissive-2.0"
	match.Attribution = "© Overture Maps Foundation (meta)"
	match.URL = &site

	cases := []struct {
		name     string
		r        VenueRecord
		newVenue bool
	}{
		{"match: similar name 40 m away", match, false},
		{"near miss: same name 120 m away", venueRec("overture", "ov-far", "Kingston Mines", 41.92860+0.00108, -87.64900), true},
		{"near miss: different name 10 m away", venueRec("overture", "ov-diff", "Blues Lounge", 41.92860+0.00009, -87.64900), true},
	}
	for _, c := range cases {
		out := upsertVenue(t, c.r)
		if out.NewVenue != c.newVenue || out.Result != resultInserted {
			t.Errorf("%s: outcome = %+v", c.name, out)
		}
		if !c.newVenue && out.VenueID != seed.VenueID {
			t.Errorf("%s: linked to %s, want %s", c.name, out.VenueID, seed.VenueID)
		}
	}
	if n := count(t, `SELECT count(*) FROM venue_sources WHERE venue_id = $1`, seed.VenueID); n != 2 {
		t.Errorf("seed venue has %d sources, want 2", n)
	}
	var name string
	var gotURL *string
	_ = db.Pool.QueryRow(t.Context(), `SELECT name, url FROM venues WHERE id = $1`, seed.VenueID).Scan(&name, &gotURL)
	if name != "Kingston Mines" || gotURL == nil || *gotURL != site {
		t.Errorf("merged venue = %q %v", name, gotURL)
	}

	// Idempotent rerun keeps the link with nothing changed.
	again := upsertVenue(t, match)
	if again.VenueID != seed.VenueID || again.NewVenue || again.Result != resultUnchanged {
		t.Errorf("rerun = %+v", again)
	}
	if n := count(t, `SELECT count(*) FROM venues`); n != 3 {
		t.Errorf("venues = %d, want 3", n)
	}
}

func TestVenueMatcherLinksToTicketmasterWithoutOverwriting(t *testing.T) {
	resetVenues(t)
	metro, err := LoadMetro(t.Context(), testDeps(), "chicago")
	if err != nil {
		t.Fatal(err)
	}
	tx, err := db.Pool.Begin(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	tmURL := "https://www.ticketmaster.com/empty-bottle"
	tmID, _, err := upsertTMVenue(t.Context(), tx, venueRow{
		SourceID: "FXV001", Name: "Empty Bottle", Line1: ptr("1035 N Western Ave"),
		City: ptr("Chicago"), State: ptr("IL"), URL: &tmURL, Lat: ebLat, Lon: ebLon,
	}, metro.ID, tmNow())
	if err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(t.Context()); err != nil {
		t.Fatal(err)
	}

	// OSM venue at the same spot with different name/URL/line2 must link without overwriting any TM field.
	osmRec := venueRec("osm", "node/9901", "The Empty Bottle", ebLat+0.00018, ebLon)
	osmRec.Line1 = ptr("1035 North Western Avenue")
	osmRec.Line2 = ptr("Suite 1")
	osmRec.URL = ptr("https://www.emptybottle.com/")
	out := upsertVenue(t, osmRec)
	if out.VenueID != tmID || out.NewVenue || out.Result != resultInserted {
		t.Fatalf("osm match = %+v, want link to %s", out, tmID)
	}
	if n := count(t, `SELECT count(*) FROM venues`); n != 1 {
		t.Errorf("venues = %d, want 1", n)
	}
	if n := count(t, `SELECT count(*) FROM venue_sources WHERE venue_id = $1`, tmID); n != 2 {
		t.Errorf("venue_sources = %d, want 2", n)
	}

	var name string
	var line1, line2, u *string
	_ = db.Pool.QueryRow(t.Context(), `SELECT name, address_line1, address_line2, url FROM venues WHERE id = $1`, tmID).
		Scan(&name, &line1, &line2, &u)
	if name != "Empty Bottle" || str(line1) != "1035 N Western Ave" || line2 != nil || str(u) != tmURL {
		t.Errorf("ticketmaster venue was overwritten: %q %q %q %q", name, str(line1), str(line2), str(u))
	}
}

func TestVenueMatcherLeavesClaimedVenueUntouched(t *testing.T) {
	resetVenues(t)
	metro, err := LoadMetro(t.Context(), testDeps(), "chicago")
	if err != nil {
		t.Fatal(err)
	}

	// Run inside one rolled-back transaction so we can test with a claimed_at column
	// (which S3 adds) without altering the shared test database schema.
	tx, err := db.Pool.Begin(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(t.Context()) }()

	if _, err := tx.Exec(t.Context(), `ALTER TABLE venues ADD COLUMN IF NOT EXISTS claimed_at timestamptz`); err != nil {
		t.Fatal(err)
	}

	orig := venueRec("osm", "node/555", "Elastic Arts", 41.93170, -87.71350)
	orig.Line1 = ptr("3429 W Diversey Ave")
	orig.URL = ptr("https://elasticarts.org/")
	seed, err := UpsertVenue(t.Context(), tx, metro.ID, orig, MatchConfig{RadiusMeters: 75, MinSimilarity: 0.6}, tmNow())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(t.Context(), `UPDATE venues SET claimed_at = now(), address_line1 = '3429 W Diversey', url = 'https://claimed.example/' WHERE id = $1`, seed.VenueID); err != nil {
		t.Fatal(err)
	}

	// Re-syncing the sole OSM source with modified fields must update venue_sources but leave venues untouched.
	orig.Name = "Elastic Arts Foundation"
	orig.Line1 = ptr("9999 Other St")
	orig.URL = ptr("https://osm-new.example/")
	orig.Raw = json.RawMessage(`{"id":"node/555","v":2}`)
	resync, err := UpsertVenue(t.Context(), tx, metro.ID, orig, MatchConfig{RadiusMeters: 75, MinSimilarity: 0.6}, tmNow())
	if err != nil {
		t.Fatal(err)
	}
	if resync.VenueID != seed.VenueID || resync.Result != resultUpdated {
		t.Errorf("resync = %+v", resync)
	}

	var name string
	var line1, u *string
	if err := tx.QueryRow(t.Context(), `SELECT name, address_line1, url FROM venues WHERE id = $1`, seed.VenueID).Scan(&name, &line1, &u); err != nil {
		t.Fatal(err)
	}
	if name != "Elastic Arts" || str(line1) != "3429 W Diversey" || str(u) != "https://claimed.example/" {
		t.Errorf("claimed venue was overwritten: %q %q %q", name, str(line1), str(u))
	}
}

func TestOSMVenueTags(t *testing.T) {
	for _, c := range []struct {
		tags map[string]string
		want bool
	}{
		{map[string]string{"amenity": "music_venue"}, true},
		{map[string]string{"amenity": "concert_hall"}, true},
		{map[string]string{"amenity": "bar", "live_music": "yes"}, true},
		{map[string]string{"amenity": "bar", "music": "live"}, true},
		{map[string]string{"amenity": "nightclub", "live_music": "yes"}, true},
		{map[string]string{"amenity": "pub", "live_music": "yes"}, true},
		{map[string]string{"amenity": "bar"}, false},
		{map[string]string{"amenity": "nightclub"}, false},
		{map[string]string{"amenity": "pub"}, false},
		{map[string]string{"amenity": "bar", "live_music": "no"}, false},
		{map[string]string{"shop": "music"}, false},
	} {
		if got := isOSMVenue(c.tags); got != c.want {
			t.Errorf("isOSMVenue(%v) = %v, want %v", c.tags, got, c.want)
		}
	}
}

func TestOvertureVenueTaxonomy(t *testing.T) {
	for _, c := range []struct {
		hierarchy []string
		want      bool
	}{
		{[]string{"arts_and_entertainment", "music_venue"}, true},
		{[]string{"arts_and_entertainment", "concert_hall"}, true},
		{[]string{"arts_and_entertainment", "music_venue", "jazz_and_blues"}, true},
		{[]string{"arts_and_entertainment", "amphitheater"}, true},
		{[]string{"arts_and_entertainment", "opera_house"}, true},
		{[]string{"eat_and_drink", "bar"}, false},
		{[]string{"arts_and_entertainment", "nightclub"}, false},
		{[]string{"arts_and_entertainment", "theater"}, false},
		{nil, false},
	} {
		if got := isOvertureVenue(c.hierarchy); got != c.want {
			t.Errorf("isOvertureVenue(%v) = %v, want %v", c.hierarchy, got, c.want)
		}
	}
}

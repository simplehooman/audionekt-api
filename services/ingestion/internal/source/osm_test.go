package source

import (
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func resetPlaces(t *testing.T) { db.Truncate(t, "place_sources", "places") }

// overpassServer serves the recorded fixture, after `failures` 504s.
func overpassServer(t *testing.T, failures int32) (*httptest.Server, *atomic.Int32, *atomic.Value) {
	t.Helper()
	raw, err := os.ReadFile("testdata/osm/overpass.json")
	if err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	var lastQuery atomic.Value
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := calls.Add(1)
		body, _ := io.ReadAll(r.Body)
		form, _ := url.ParseQuery(string(body))
		lastQuery.Store(r.Method + " " + r.UserAgent() + "\n" + form.Get("data"))
		if n <= failures {
			http.Error(w, "Gateway Timeout", http.StatusGatewayTimeout)
			return
		}
		_, _ = w.Write(raw)
	}))
	t.Cleanup(srv.Close)
	return srv, &calls, &lastQuery
}

func newOSM(endpoint string) *OSM {
	return &OSM{
		Endpoint: endpoint,
		Client:   &HTTPClient{Budget: 4, MaxAttempts: 4, BaseBackoff: time.Millisecond, UserAgent: UserAgent},
		Match:    MatchConfig{RadiusMeters: 75, MinSimilarity: 0.6},
		Now:      tmNow,
	}
}

func placeIDs(t *testing.T) map[string]string {
	t.Helper()
	rows, err := db.Pool.Query(t.Context(), `SELECT source || ':' || source_id, place_id::text FROM place_sources`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	ids := map[string]string{}
	for rows.Next() {
		var k, v string
		if err := rows.Scan(&k, &v); err != nil {
			t.Fatal(err)
		}
		ids[k] = v
	}
	return ids
}

func count(t *testing.T, sql string, args ...any) int {
	t.Helper()
	var n int
	if err := db.Pool.QueryRow(t.Context(), sql, args...).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

func TestOSMSyncFixture(t *testing.T) {
	resetPlaces(t)
	srv, calls, query := overpassServer(t, 0)
	counts, err := newOSM(srv.URL).Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	// 9 mapped elements; the radio studio and the unnamed shop are skipped.
	if counts != (Counts{Inserted: 9, Skipped: 2}) {
		t.Errorf("counts = %+v", counts)
	}
	if calls.Load() != 1 {
		t.Errorf("calls = %d, want one query per run", calls.Load())
	}
	q := query.Load().(string)
	if !strings.HasPrefix(q, "POST "+UserAgent+"\n") || !strings.Contains(q, "[bbox:41.") {
		t.Errorf("request = %q", q)
	}

	got := map[string]string{}
	rows, _ := db.Pool.Query(t.Context(), `
		SELECT s.source_id, p.category || '|' || p.name || '|' || coalesce(p.address_line1, '') || '|' ||
		       coalesce(p.address_line2, '') || '|' || coalesce(p.website, '') || '|' || coalesce(p.phone, '') || '|' ||
		       round(ST_Y(p.location::geometry)::numeric, 7) || ',' || round(ST_X(p.location::geometry)::numeric, 7) || '|' ||
		       s.license || '|' || s.attribution || '|' || (s.raw->>'type')
		FROM place_sources s JOIN places p ON p.id = s.place_id`)
	for rows.Next() {
		var k, v string
		_ = rows.Scan(&k, &v)
		got[k] = v
	}
	rows.Close()
	// Spot checks; the fixture's other real elements map the same way.
	want := map[string]string{
		"node/3570222098": "record_store|Reckless Records|1379 North Milwaukee Avenue||https://www.reckless.com/||41.9070052,-87.6719041|ODbL-1.0|© OpenStreetMap contributors|node",
		"way/209455027":   "recording_studio|Electrical Audio|2621 West Belmont Avenue||||41.9391542,-87.6937859|ODbL-1.0|© OpenStreetMap contributors|way",
		"node/8883998906": "record_store|Laurie's Planet of Sound|4639 North Lincoln Avenue||http://www.lauriesplanetofsound.com/|+1-773-271-3569|41.9660081,-87.6866698|ODbL-1.0|© OpenStreetMap contributors|node",
		"relation/3007":   "rehearsal_space|Ravenswood Rehearsal Rooms||2F|||41.9662400,-87.6900700|ODbL-1.0|© OpenStreetMap contributors|relation",
		"node/1008":       "rehearsal_space|Pilsen Practice Rooms|||||41.8570000,-87.6600000|ODbL-1.0|© OpenStreetMap contributors|node",
	}
	for k, v := range want {
		if got[k] != v {
			t.Errorf("%s:\n got %q\nwant %q", k, got[k], v)
		}
	}
	if len(got) != 9 {
		t.Errorf("place_sources = %v", got)
	}
}

func TestOSMRerunCreatesNoPlaces(t *testing.T) {
	resetPlaces(t)
	srv, _, _ := overpassServer(t, 0)
	if _, err := newOSM(srv.URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	before := placeIDs(t)
	counts, err := newOSM(srv.URL).Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	if counts != (Counts{Unchanged: 9, Skipped: 2}) {
		t.Errorf("rerun counts = %+v", counts)
	}
	after := placeIDs(t)
	for k, v := range before {
		if after[k] != v {
			t.Errorf("%s re-linked from %s to %s", k, v, after[k])
		}
	}
	if n := count(t, `SELECT count(*) FROM places`); n != 9 {
		t.Errorf("places = %d", n)
	}
}

func TestOSMBacksOffOnGatewayTimeout(t *testing.T) {
	resetPlaces(t)
	srv, calls, _ := overpassServer(t, 2)
	if _, err := newOSM(srv.URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	if calls.Load() != 3 {
		t.Errorf("calls = %d", calls.Load())
	}
}

func TestOSMFailsOnOverpassRemark(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"elements":[],"remark":"runtime error: Query timed out in \"query\" at line 3 after 181 seconds."}`))
	}))
	defer srv.Close()
	if _, err := newOSM(srv.URL).Sync(t.Context(), testDeps()); err == nil || !strings.Contains(err.Error(), "timed out") {
		t.Errorf("err = %v", err)
	}
}

func TestOverpassQueryCoversEveryMappedTag(t *testing.T) {
	q := OverpassQuery(Metro{MinLat: 41.6, MinLon: -88.0, MaxLat: 42.1, MaxLon: -87.5})
	for _, want := range []string{
		"[bbox:41.60000,-88.00000,42.10000,-87.50000]",
		`nwr["shop"="music"];`,
		`nwr["shop"="musical_instrument"];`,
		`nwr["amenity"="studio"]["studio"~"^(audio|music|recording)$"];`,
		`nwr["amenity"="studio"]["studio"~"^(musical_instrument_practice|rehearsal)$"];`,
		`nwr["amenity"="rehearsal_studio"];`,
		`nwr["amenity"="music_venue"];`,
		`nwr["amenity"="concert_hall"];`,
		`nwr["amenity"="nightclub"]["live_music"="yes"];`,
		`nwr["amenity"="bar"]["live_music"="yes"];`,
		`nwr["amenity"="pub"]["live_music"="yes"];`,
		"out center tags;",
	} {
		if !strings.Contains(q, want) {
			t.Errorf("query missing %q:\n%s", want, q)
		}
	}
}

func TestOSMCategory(t *testing.T) {
	for _, c := range []struct {
		tags map[string]string
		want string
	}{
		{map[string]string{"shop": "music"}, "record_store"},
		{map[string]string{"shop": "musical_instrument"}, "instrument_store"},
		{map[string]string{"amenity": "studio", "studio": "audio"}, "recording_studio"},
		{map[string]string{"amenity": "studio", "studio": "recording"}, "recording_studio"},
		{map[string]string{"amenity": "studio", "studio": "rehearsal"}, "rehearsal_space"},
		{map[string]string{"amenity": "rehearsal_studio"}, "rehearsal_space"},
		{map[string]string{"amenity": "studio", "studio": "television"}, ""},
		{map[string]string{"amenity": "studio"}, ""},
		{map[string]string{"shop": "hifi"}, ""},
	} {
		if got := osmCategory(c.tags); got != c.want {
			t.Errorf("osmCategory(%v) = %q, want %q", c.tags, got, c.want)
		}
	}
}

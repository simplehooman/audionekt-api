package source

import (
	"strings"
	"testing"
)

const overtureFixture = "testdata/overture/places.parquet"

func newOverture() *Overture {
	return &Overture{
		Path: overtureFixture, MinConfidence: 0.5, Now: tmNow,
		Match: MatchConfig{RadiusMeters: 75, MinSimilarity: 0.6},
	}
}

func loadOSMFixture(t *testing.T) {
	t.Helper()
	srv, _, _ := overpassServer(t, 0)
	if _, err := newOSM(srv.URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
}

func TestOvertureMergesWithOSM(t *testing.T) {
	resetPlaces(t)
	loadOSMFixture(t)

	counts, err := newOverture().Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	// 15 fixture rows. Dusty Groove and Shuga Records (unmapped categories) are filtered
	// out by the query; XTAL (confidence 0.39) and General Music (permanently closed)
	// are skipped.
	if counts != (Counts{Inserted: 11, Skipped: 2}) {
		t.Errorf("counts = %+v", counts)
	}
	// 9 OSM places + 6 Overture-only ones; the other 5 Overture records joined OSM places.
	if n := count(t, `SELECT count(*) FROM places`); n != 15 {
		t.Errorf("places = %d", n)
	}
	linked := map[string]string{
		"c84cf066-fd6c-4c04-b3cc-4d6e75f52839": "node/3570222098", // Reckless Records, Wicker Park
		"6beaf87f-6a14-4f06-9a34-13c4d86761ea": "node/2819285778", // Reckless Records, Loop
		"2850e51c-8497-48c7-8f9d-f6f024fdb680": "way/209455027",   // Electrical Audio
		"57b53b95-d28a-456f-af0a-769886ddb26e": "node/8883998906", // Laurie's Planet of Sound
		"4f61e012-f9ce-443b-9e1b-666f2d890433": "way/210321868",   // Guitar Center
	}
	for ov, osm := range linked {
		if n := count(t, `
			SELECT count(*) FROM place_sources a JOIN place_sources b ON a.place_id = b.place_id
			WHERE a.source = 'overture' AND a.source_id = $1 AND b.source = 'osm' AND b.source_id = $2`, ov, osm); n != 1 {
			t.Errorf("overture %s is not on the same place as %s", ov, osm)
		}
	}
	if n := count(t, `SELECT count(*) FROM places p WHERE (SELECT count(*) FROM place_sources s WHERE s.place_id = p.id) = 2`); n != 5 {
		t.Errorf("places with two sources = %d", n)
	}

	type row struct{ category, license, attribution, state, phone string }
	get := func(id string) row {
		t.Helper()
		var r row
		if err := db.Pool.QueryRow(t.Context(), `
			SELECT p.category, s.license, s.attribution, coalesce(p.state, ''), coalesce(p.phone, '')
			FROM place_sources s JOIN places p ON p.id = s.place_id
			WHERE s.source = 'overture' AND s.source_id = $1`, id).Scan(&r.category, &r.license, &r.attribution, &r.state, &r.phone); err != nil {
			t.Fatalf("%s: %v", id, err)
		}
		return r
	}
	for id, want := range map[string]row{
		// music_production named "...Rehearsal Studios" is a rehearsal space.
		"4c4492db-22ff-49df-8546-7ccfd28dc1c0": {"rehearsal_space", "CDLA-Permissive-2.0", "© Overture Maps Foundation (meta)", "IL", "+13124464866"},
		"c396d984-7e4b-4fc4-8c80-23f98cedb6de": {"recording_studio", "Apache-2.0", "© Overture Maps Foundation (Foursquare)", "IL", "+13126250798"},
		"bcc4f49b-bca1-4f2e-813c-a705d90bafd7": {"record_store", "Apache-2.0", "© Overture Maps Foundation (Foursquare)", "IL", "+13128889629"},
		"826ad1ad-f45b-4d45-abb1-6ba60b10c805": {"instrument_store", "CDLA-Permissive-2.0", "© Overture Maps Foundation (meta)", "IL", "+17735257773"},
		"3a0a9033-6a88-4c51-bd91-68d7524ea9e9": {"rehearsal_space", "CDLA-Permissive-2.0", "© Overture Maps Foundation (BrightQuery)", "IL", "+17732877700"},
		// Joined an OSM place: keeps the OSM name and fills the phone OSM didn't have.
		"c84cf066-fd6c-4c04-b3cc-4d6e75f52839": {"record_store", "CDLA-Permissive-2.0", "© Overture Maps Foundation (meta)", "IL", "+17732353727"},
	} {
		if got := get(id); got != want {
			t.Errorf("%s = %+v, want %+v", id, got, want)
		}
	}

	again, err := newOverture().Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	if again != (Counts{Unchanged: 11, Skipped: 2}) {
		t.Errorf("rerun counts = %+v", again)
	}
	if n := count(t, `SELECT count(*) FROM places`); n != 15 {
		t.Errorf("places after rerun = %d", n)
	}
}

func TestOvertureConfidenceFilter(t *testing.T) {
	resetPlaces(t)
	o := newOverture()
	o.MinConfidence = 0.3
	counts, err := o.Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	if counts != (Counts{Inserted: 12, Skipped: 1}) {
		t.Errorf("counts = %+v", counts)
	}
	if n := count(t, `SELECT count(*) FROM place_sources WHERE source_id = '4b57823f-4ce3-47ab-aefb-e947039901f6'`); n != 1 {
		t.Error("XTAL (confidence 0.39) should load at a 0.3 threshold")
	}
}

func TestOvertureCategory(t *testing.T) {
	for _, c := range []struct {
		hierarchy []string
		name      string
		want      string
	}{
		{[]string{"shopping", "specialty_store", "books_music_and_video_store", "vinyl_record_store"}, "Pinwheel Records", "record_store"},
		{[]string{"shopping", "specialty_store", "books_music_and_video_store", "music_and_dvd_store"}, "Reckless Records", "record_store"},
		{[]string{"shopping", "specialty_store", "books_music_and_video_store", "bookstore"}, "Myopic Books", ""},
		{[]string{"shopping", "specialty_store", "musical_instrument_and_pro_audio_store", "musical_instrument_store", "guitar_store"}, "Guitar Works", "instrument_store"},
		{[]string{"shopping", "specialty_store", "musical_instrument_and_pro_audio_store", "a_future_subcategory"}, "Synth Shop", "instrument_store"},
		{[]string{"services_and_business", "media_service", "recording_and_rehearsal_studio"}, "Electrical Audio", "recording_studio"},
		{[]string{"services_and_business", "media_service", "recording_and_rehearsal_studio"}, "Superior Rehearsal Studios", "rehearsal_space"},
		{[]string{"services_and_business", "media_service", "record_label"}, "Shuga Records", ""},
		{nil, "Nothing", ""},
	} {
		if got := overtureCategory(c.hierarchy, c.name); got != c.want {
			t.Errorf("overtureCategory(%v, %q) = %q, want %q", c.hierarchy, c.name, got, c.want)
		}
	}
}

func TestOvertureQueryFiltersByBBoxAndCategory(t *testing.T) {
	q := overtureQuery("s3://bucket/it's/*.parquet", Metro{MinLat: 41.19, MinLon: -88.71, MaxLat: 42.5, MaxLon: -87.5})
	for _, want := range []string{
		`read_parquet('s3://bucket/it''s/*.parquet', hive_partitioning = false)`,
		"bbox.xmin <= -87.500000 AND bbox.xmax >= -88.710000 AND bbox.ymin <= 42.500000 AND bbox.ymax >= 41.190000",
		"'vinyl_record_store'",
		"'recording_and_rehearsal_studio'",
		"'music_venue'",
		"'concert_hall'",
		"'jazz_and_blues'",
	} {
		if !strings.Contains(q, want) {
			t.Errorf("query missing %q:\n%s", want, q)
		}
	}
}

func TestOvertureFromEnv(t *testing.T) {
	t.Setenv("INGEST_MODE", "live")
	o, err := OvertureFromEnv()
	if err != nil {
		t.Fatal(err)
	}
	if o.Path != "s3://overturemaps-us-west-2/release/"+OvertureRelease+"/theme=places/type=place/*.parquet" || o.MinConfidence != 0.5 {
		t.Errorf("defaults = %+v", o)
	}
	t.Setenv("INGEST_OVERTURE_RELEASE", "2026-10-21.0")
	t.Setenv("INGEST_OVERTURE_BASE_URL", "/data/overture/")
	t.Setenv("INGEST_OVERTURE_MIN_CONFIDENCE", "0.7")
	if o, err = OvertureFromEnv(); err != nil || o.Path != "/data/overture/2026-10-21.0/theme=places/type=place/*.parquet" || o.MinConfidence != 0.7 {
		t.Errorf("overrides = %+v, %v", o, err)
	}
	t.Setenv("INGEST_OVERTURE_MIN_CONFIDENCE", "2")
	if _, err := OvertureFromEnv(); err == nil {
		t.Error("expected an error for confidence > 1")
	}
}

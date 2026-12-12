package source

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"sync"
	"testing"
	"time"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/eventschema"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/outbox"
)

var tmNow = func() time.Time { return time.Date(2026, 12, 7, 12, 0, 0, 0, time.UTC) }

func testDeps() Deps { return Deps{DB: db.Pool, Log: slog.New(slog.DiscardHandler)} }

func newTM(baseURL string) *Ticketmaster {
	return &Ticketmaster{
		APIKey: "test-key", BaseURL: baseURL, HorizonDays: 180, SliceDays: 180, Now: tmNow,
		Client: &HTTPClient{BaseBackoff: time.Millisecond},
	}
}

// fixtureServer serves the recorded page for page 0 of every slice it is asked for.
func fixtureServer(t *testing.T, path string, edit func(map[string]any)) *httptest.Server {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/events.json" || r.URL.Query().Get("apikey") != "test-key" ||
			r.URL.Query().Get("classificationName") != "Music" {
			http.Error(w, "unexpected request "+r.URL.String(), http.StatusBadRequest)
			return
		}
		var doc map[string]any
		_ = json.Unmarshal(raw, &doc)
		if edit != nil {
			edit(doc)
		}
		_ = json.NewEncoder(w).Encode(doc)
	}))
	t.Cleanup(srv.Close)
	return srv
}

func resetEvents(t *testing.T) { db.Truncate(t, "shows", "venues", "ingestion_outbox") }

func TestTicketmasterMapsFixture(t *testing.T) {
	resetEvents(t)
	srv := fixtureServer(t, "testdata/ticketmaster/events_page.json", nil)
	counts, err := newTM(srv.URL).Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	// 2 venues + 4 shows inserted; no coordinates and outside the metro are skipped.
	if counts != (Counts{Inserted: 6, Skipped: 2}) {
		t.Errorf("counts = %+v", counts)
	}

	type show struct {
		name, status, tz, venue        string
		startsAt                       time.Time
		localDate                      string
		tba                            bool
		genre, subGenre, ticket, image *string
		performers                     []string
	}
	get := func(id string) show {
		t.Helper()
		var s show
		err := db.Pool.QueryRow(t.Context(), `
			SELECT s.name, s.status, s.timezone, v.name, s.starts_at, s.local_date::text, s.time_tba,
			       s.genre, s.sub_genre, s.ticket_url, s.image_url, s.performers
			FROM shows s JOIN venues v ON v.id = s.venue_id
			WHERE s.source = 'ticketmaster' AND s.source_id = $1`, id,
		).Scan(&s.name, &s.status, &s.tz, &s.venue, &s.startsAt, &s.localDate, &s.tba,
			&s.genre, &s.subGenre, &s.ticket, &s.image, &s.performers)
		if err != nil {
			t.Fatalf("show %s: %v", id, err)
		}
		return s
	}

	kv := get("vvG1HZ9KbV6xYj")
	if kv.venue != "Metro" || kv.status != "scheduled" || kv.tz != "America/Chicago" || kv.tba ||
		!kv.startsAt.Equal(time.Date(2027, 1, 17, 2, 0, 0, 0, time.UTC)) || kv.localDate != "2027-01-16" ||
		*kv.genre != "Rock" || *kv.subGenre != "Indie Rock" ||
		*kv.image != "https://s1.ticketm.net/dam/a/1d1/kv_TABLET_LANDSCAPE_LARGE_16_9.jpg" ||
		*kv.ticket != "https://www.ticketmaster.com/kurt-vile-chicago-illinois-01-16-2027/event/04006153A1B2C3D4" ||
		len(kv.performers) != 2 || kv.performers[1] != "Cassandra Jenkins" {
		t.Errorf("mapped show = %+v", kv)
	}

	if c := get("vvG1fZ9KbXmCancel"); c.status != "cancelled" || c.venue != "Thalia Hall" {
		t.Errorf("cancelled show = %+v", c)
	}

	tba := get("vvG1HZ9KbTbaTime")
	// Local midnight in Chicago (UTC-6 in February), flagged TBA.
	if !tba.tba || !tba.startsAt.Equal(time.Date(2027, 2, 5, 6, 0, 0, 0, time.UTC)) || tba.subGenre != nil || tba.image != nil {
		t.Errorf("TBA show = %+v", tba)
	}

	// No dateTime: local time converted with the event's timezone. Primary classification wins.
	rs := get("vvG1HZ9KbResched")
	if rs.status != "rescheduled" || !rs.startsAt.Equal(time.Date(2027, 3, 13, 2, 0, 0, 0, time.UTC)) || *rs.genre != "Folk" {
		t.Errorf("rescheduled show = %+v", rs)
	}

	var n int
	_ = db.Pool.QueryRow(t.Context(), `SELECT count(*) FROM venues WHERE source_id IN ('KovZ917NoLoc', 'KovZ917Mke1')`).Scan(&n)
	if n != 0 {
		t.Errorf("%d skipped venues were stored", n)
	}
	var lat, lon float64
	var addr, metroSlug string
	_ = db.Pool.QueryRow(t.Context(), `
		SELECT ST_Y(v.location::geometry), ST_X(v.location::geometry), v.address_line1, m.slug
		FROM venues v JOIN metros m ON m.id = v.metro_id WHERE v.source_id = 'KovZpZAEkn6A'`).Scan(&lat, &lon, &addr, &metroSlug)
	if lat != 41.94968 || lon != -87.65813 || addr != "3730 N. Clark St." || metroSlug != "chicago" {
		t.Errorf("venue = %v %v %q %q", lat, lon, addr, metroSlug)
	}
}

func TestTicketmasterRerunIsIdempotent(t *testing.T) {
	resetEvents(t)
	srv := fixtureServer(t, "testdata/ticketmaster/events_page.json", nil)
	if _, err := newTM(srv.URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	var before time.Time
	_ = db.Pool.QueryRow(t.Context(), `SELECT max(last_synced_at) FROM shows`).Scan(&before)

	tm := newTM(srv.URL)
	tm.Now = func() time.Time { return tmNow().Add(time.Hour) }
	counts, err := tm.Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	if counts != (Counts{Unchanged: 6, Skipped: 2}) {
		t.Errorf("rerun counts = %+v", counts)
	}
	var after time.Time
	_ = db.Pool.QueryRow(t.Context(), `SELECT min(last_synced_at) FROM shows`).Scan(&after)
	if !after.After(before) {
		t.Errorf("last_synced_at not refreshed: %v -> %v", before, after)
	}
}

func TestTicketmasterStatusChangeIsAnUpdateAndVanishedShowsStay(t *testing.T) {
	resetEvents(t)
	if _, err := newTM(fixtureServer(t, "testdata/ticketmaster/events_page.json", nil).URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	// Next sync: Kurt Vile is postponed and Wilco has vanished from Ticketmaster.
	srv := fixtureServer(t, "testdata/ticketmaster/events_page.json", func(doc map[string]any) {
		events := doc["_embedded"].(map[string]any)["events"].([]any)
		kv := events[0].(map[string]any)
		kv["dates"].(map[string]any)["status"] = map[string]any{"code": "postponed"}
		doc["_embedded"].(map[string]any)["events"] = append([]any{kv}, events[2:]...)
	})
	counts, err := newTM(srv.URL).Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	if counts != (Counts{Updated: 1, Unchanged: 4, Skipped: 2}) {
		t.Errorf("counts = %+v", counts)
	}
	var status string
	_ = db.Pool.QueryRow(t.Context(), `SELECT status FROM shows WHERE source_id = 'vvG1HZ9KbV6xYj'`).Scan(&status)
	var wilco int
	_ = db.Pool.QueryRow(t.Context(), `SELECT count(*) FROM shows WHERE source_id = 'vvG1fZ9KbXmCancel'`).Scan(&wilco)
	if status != "postponed" || wilco != 1 {
		t.Errorf("status = %q, wilco rows = %d", status, wilco)
	}
}

// outboxEvent is one ingestion_outbox row as the tests read it.
type outboxEvent struct {
	// Type is the event type.
	Type string
	// Data is the envelope's data.
	Data struct {
		ShowID  string `json:"show_id"`
		VenueID string `json:"venue_id"`
		Status  string `json:"status"`
		Changes struct {
			Status   *outbox.Change[string]    `json:"status"`
			StartsAt *outbox.Change[time.Time] `json:"starts_at"`
		} `json:"changes"`
	}
}

// outboxEvents returns the outbox rows in publish order, validating each envelope.
func outboxEvents(t *testing.T) []outboxEvent {
	t.Helper()
	rows, err := db.Pool.Query(t.Context(), `SELECT type, payload FROM ingestion_outbox ORDER BY created_at, id`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var events []outboxEvent
	for rows.Next() {
		var typ string
		var payload []byte
		if err := rows.Scan(&typ, &payload); err != nil {
			t.Fatal(err)
		}
		eventschema.Validate(t, payload)
		var e outboxEvent
		if err := json.Unmarshal(payload, &e); err != nil {
			t.Fatal(err)
		}
		if e.Type != typ {
			t.Errorf("row type %s holds a %s envelope", typ, e.Type)
		}
		events = append(events, e)
	}
	return events
}

func showID(t *testing.T, sourceID string) string {
	t.Helper()
	var id string
	if err := db.Pool.QueryRow(t.Context(), `SELECT id::text FROM shows WHERE source = 'ticketmaster' AND source_id = $1`, sourceID).Scan(&id); err != nil {
		t.Fatal(err)
	}
	return id
}

func TestTicketmasterWritesShowEventsToTheOutbox(t *testing.T) {
	resetEvents(t)
	fixture := "testdata/ticketmaster/events_page.json"
	if _, err := newTM(fixtureServer(t, fixture, nil).URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	created := outboxEvents(t)
	var shows int
	_ = db.Pool.QueryRow(t.Context(), `SELECT count(*) FROM shows`).Scan(&shows)
	if len(created) != shows {
		t.Fatalf("%d events for %d new shows", len(created), shows)
	}
	for _, e := range created {
		if e.Type != "show.created" || e.Data.ShowID == "" || e.Data.VenueID == "" || e.Data.Status == "" {
			t.Errorf("event = %+v", e)
		}
	}

	// An unchanged rerun writes nothing.
	if _, err := newTM(fixtureServer(t, fixture, nil).URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	if n := len(outboxEvents(t)); n != len(created) {
		t.Fatalf("unchanged rerun: %d events, want %d", n, len(created))
	}

	// Kurt Vile is postponed, the rescheduled show moves 90 minutes later, the TBA show is
	// cancelled and Wilco's name changes (not a published field).
	byID := func(doc map[string]any, id string) map[string]any {
		for _, e := range doc["_embedded"].(map[string]any)["events"].([]any) {
			if ev := e.(map[string]any); ev["id"] == id {
				return ev
			}
		}
		t.Fatalf("no fixture event %s", id)
		return nil
	}
	srv := fixtureServer(t, fixture, func(doc map[string]any) {
		byID(doc, "vvG1HZ9KbV6xYj")["dates"].(map[string]any)["status"] = map[string]any{"code": "postponed"}
		byID(doc, "vvG1HZ9KbResched")["dates"].(map[string]any)["start"].(map[string]any)["localTime"] = "21:30:00"
		byID(doc, "vvG1HZ9KbTbaTime")["dates"].(map[string]any)["status"] = map[string]any{"code": "cancelled"}
		byID(doc, "vvG1fZ9KbXmCancel")["name"] = "Wilco (renamed)"
	})
	if _, err := newTM(srv.URL).Sync(t.Context(), testDeps()); err != nil {
		t.Fatal(err)
	}
	changes := map[string]outboxEvent{}
	for _, e := range outboxEvents(t)[len(created):] {
		changes[e.Data.ShowID] = e
	}
	if len(changes) != 3 {
		t.Fatalf("changes = %+v, want 3 events", changes)
	}
	kv := changes[showID(t, "vvG1HZ9KbV6xYj")]
	if kv.Type != "show.updated" || kv.Data.Changes.Status == nil || kv.Data.Changes.Status.To != "postponed" || kv.Data.Changes.StartsAt != nil {
		t.Errorf("postponed = %+v", kv)
	}
	moved := changes[showID(t, "vvG1HZ9KbResched")]
	if moved.Type != "show.updated" || moved.Data.Changes.Status != nil || moved.Data.Changes.StartsAt == nil ||
		moved.Data.Changes.StartsAt.To.Sub(moved.Data.Changes.StartsAt.From) != 90*time.Minute {
		t.Errorf("moved = %+v", moved)
	}
	tba := changes[showID(t, "vvG1HZ9KbTbaTime")]
	if tba.Type != "show.cancelled" || tba.Data.Changes.Status == nil || tba.Data.Changes.Status.To != "cancelled" {
		t.Errorf("cancelled = %+v", tba)
	}
}

func TestTicketmasterRollsBackTheOutboxWithThePage(t *testing.T) {
	resetEvents(t)
	// A show whose venue_id is gone makes the page's transaction fail after some upserts.
	tx, err := db.Pool.Begin(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(t.Context()) }()
	row := showRow{SourceID: "rollback-test", Name: "x", StartsAt: time.Now().UTC(), LocalDate: time.Now().UTC(), Timezone: "UTC", Status: "scheduled"}
	if _, err := upsertTMShow(t.Context(), tx, row, "00000000-0000-0000-0000-000000000000", time.Now()); err == nil {
		t.Fatal("expected a foreign key error")
	}
	_ = tx.Rollback(t.Context())
	var n int
	_ = db.Pool.QueryRow(t.Context(), `SELECT count(*) FROM ingestion_outbox`).Scan(&n)
	if n != 0 {
		t.Errorf("%d outbox rows survived a rolled-back upsert", n)
	}
}

// syntheticServer pretends Ticketmaster has `total` events, one every two hours from
// `from`, all at Metro, and pages them like Discovery does.
type syntheticServer struct {
	from  time.Time
	total int

	mu       sync.Mutex
	requests []string
}

func (s *syntheticServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	start, _ := time.Parse(time.RFC3339, q.Get("startDateTime"))
	end, _ := time.Parse(time.RFC3339, q.Get("endDateTime"))
	page, _ := strconv.Atoi(q.Get("page"))
	size, _ := strconv.Atoi(q.Get("size"))
	s.mu.Lock()
	s.requests = append(s.requests, fmt.Sprintf("%s..%s p%d", q.Get("startDateTime"), q.Get("endDateTime"), page))
	s.mu.Unlock()
	if size*page >= 1000 {
		http.Error(w, `{"errors":[{"code":"DIS1035","detail":"API Limits Exceeded: Max paging depth exceeded. (page * size) must be less than 1,000"}]}`, http.StatusBadRequest)
		return
	}

	var matching []map[string]any
	for i := range s.total {
		at := s.from.Add(time.Duration(i) * 2 * time.Hour)
		if at.Before(start) || at.After(end) {
			continue
		}
		matching = append(matching, map[string]any{
			"id": fmt.Sprintf("synthetic-%04d", i), "name": fmt.Sprintf("Show %d", i),
			"dates": map[string]any{
				"start":    map[string]any{"localDate": at.In(chicago()).Format(time.DateOnly), "dateTime": at.Format(time.RFC3339)},
				"timezone": "America/Chicago", "status": map[string]any{"code": "onsale"},
			},
			"_embedded": map[string]any{"venues": []any{map[string]any{
				"id": "KovZpZAEkn6A", "name": "Metro",
				"location": map[string]any{"latitude": "41.94968", "longitude": "-87.65813"},
			}}},
		})
	}
	lo, hi := min(page*size, len(matching)), min((page+1)*size, len(matching))
	_ = json.NewEncoder(w).Encode(map[string]any{
		"_embedded": map[string]any{"events": matching[lo:hi]},
		"page":      map[string]any{"size": size, "totalElements": len(matching), "totalPages": (len(matching) + size - 1) / size, "number": page},
	})
}

func chicago() *time.Location {
	loc, _ := time.LoadLocation("America/Chicago")
	return loc
}

func TestTicketmasterSplitsSlicesOverThePagingCap(t *testing.T) {
	resetEvents(t)
	// Window starts at local midnight on 2026-12-07 (06:00 UTC). 1,440 events over 120
	// days is over the 1,000 cap, so the 120-day slice must be halved.
	syn := &syntheticServer{from: time.Date(2026, 12, 7, 6, 0, 0, 0, time.UTC), total: 1440}
	srv := httptest.NewServer(syn)
	defer srv.Close()
	tm := newTM(srv.URL)
	tm.HorizonDays, tm.SliceDays = 120, 120

	counts, err := tm.Sync(t.Context(), testDeps())
	if err != nil {
		t.Fatal(err)
	}
	// 1 venue + 1,440 shows; every event lands in exactly one slice.
	if counts != (Counts{Inserted: 1441}) {
		t.Errorf("counts = %+v", counts)
	}
	// 1 probe of the full window, then two 60-day halves of 720 events = 4 pages each.
	if len(syn.requests) != 9 {
		t.Errorf("requests = %d: %v", len(syn.requests), syn.requests)
	}
	var n int
	_ = db.Pool.QueryRow(t.Context(), `SELECT count(*) FROM shows`).Scan(&n)
	if n != 1440 {
		t.Errorf("shows = %d", n)
	}
}

func TestTicketmasterStopsAtTheCallBudget(t *testing.T) {
	resetEvents(t)
	syn := &syntheticServer{from: time.Date(2026, 12, 7, 6, 0, 0, 0, time.UTC), total: 1440}
	srv := httptest.NewServer(syn)
	defer srv.Close()
	tm := newTM(srv.URL)
	tm.HorizonDays, tm.SliceDays = 120, 120
	tm.Client.Budget = 3

	counts, err := tm.Sync(t.Context(), testDeps())
	if !errors.Is(err, ErrBudgetExhausted) {
		t.Fatalf("err = %v", err)
	}
	if len(syn.requests) != 3 || counts.Inserted != 401 {
		t.Errorf("requests = %d, counts = %+v", len(syn.requests), counts)
	}
}

func TestTicketmasterSkipsWithoutAPIKey(t *testing.T) {
	tm := newTM("http://127.0.0.1:1")
	tm.APIKey = ""
	if _, err := tm.Sync(context.Background(), testDeps()); !errors.Is(err, ErrSkipped) {
		t.Fatalf("err = %v", err)
	}
}

func TestTicketmasterFromEnv(t *testing.T) {
	t.Setenv("INGEST_MODE", "live")
	t.Setenv("TICKETMASTER_API_KEY", " k ")
	t.Setenv("INGEST_TM_HORIZON_DAYS", "30")
	t.Setenv("INGEST_TM_CALL_BUDGET", "")
	tm, err := TicketmasterFromEnv()
	if err != nil {
		t.Fatal(err)
	}
	if tm.APIKey != "k" || tm.HorizonDays != 30 || tm.Client.Budget != 1000 || tm.Client.Limiter.Limit() != 5 ||
		tm.BaseURL != "https://app.ticketmaster.com/discovery/v2" {
		t.Errorf("tm = %+v", tm)
	}
	t.Setenv("INGEST_TM_HORIZON_DAYS", "0")
	if _, err := TicketmasterFromEnv(); err == nil {
		t.Error("expected an error for a zero horizon")
	}
}

func TestTMStatus(t *testing.T) {
	for code, want := range map[string]string{
		"onsale": "scheduled", "offsale": "scheduled", "canceled": "cancelled", "cancelled": "cancelled",
		"postponed": "postponed", "rescheduled": "rescheduled", "": "scheduled",
	} {
		if got := tmStatus(code); got != want {
			t.Errorf("tmStatus(%q) = %q, want %q", code, got, want)
		}
	}
}

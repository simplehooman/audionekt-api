package source

import (
	"encoding/json"
	"io"
	"net/http"
	"testing"
	"time"
)

func TestFixtureTicketmasterShiftsDatesAndPages(t *testing.T) {
	// The fixture is anchored at 2026-12-07; ten days later every show is ten days later.
	now := time.Date(2026, 12, 17, 15, 0, 0, 0, time.UTC)
	c := &http.Client{Transport: &fixtureTransport{dir: "../../fixtures", now: func() time.Time { return now }}}
	get := func(q string) tmResponse {
		t.Helper()
		req, _ := http.NewRequestWithContext(t.Context(), http.MethodGet, fixturesURL+"/ticketmaster/events.json?size=10&"+q, nil)
		resp, err := c.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = resp.Body.Close() }()
		b, _ := io.ReadAll(resp.Body)
		var r tmResponse
		if err := json.Unmarshal(b, &r); err != nil || resp.StatusCode != 200 {
			t.Fatalf("%d %s: %v", resp.StatusCode, b, err)
		}
		return r
	}
	all := get("startDateTime=2026-12-01T00:00:00Z&endDateTime=2027-12-01T00:00:00Z")
	if all.Page.TotalElements != 78 || all.Page.TotalPages != 8 || len(all.Embedded.Events) != 10 {
		t.Fatalf("page = %+v, %d events", all.Page, len(all.Embedded.Events))
	}
	first := all.Embedded.Events[0].Dates.Start
	if first.LocalDate < "2026-12-18" {
		t.Errorf("first show %s is not after the shifted anchor", first.LocalDate)
	}
	last := get("startDateTime=2026-12-01T00:00:00Z&endDateTime=2027-12-01T00:00:00Z&page=7")
	if len(last.Embedded.Events) != 8 {
		t.Errorf("last page has %d events", len(last.Embedded.Events))
	}
	// A window with nothing in it, before the shifted dates.
	if none := get("startDateTime=2026-12-01T00:00:00Z&endDateTime=2026-12-17T00:00:00Z"); none.Page.TotalElements != 0 {
		t.Errorf("empty window has %d events", none.Page.TotalElements)
	}
	for _, e := range all.Embedded.Events {
		if s := e.Dates.Start; s.DateTime != "" {
			at, _ := time.Parse(time.RFC3339, s.DateTime)
			if got := at.In(chicago()).Format(time.DateOnly + " 15:04:05"); got != s.LocalDate+" "+s.LocalTime {
				t.Errorf("%s: dateTime %s is not localDate/localTime %s %s", e.ID, s.DateTime, s.LocalDate, s.LocalTime)
			}
		}
	}
}

// TestFixtureModeSeed runs every source as `serve` seeds them, from the committed
// fixtures, and checks the slice the stack smoke test expects.
func TestFixtureModeSeed(t *testing.T) {
	db.Truncate(t, "shows", "venue_sources", "venues", "place_sources", "places", "neighborhoods")
	t.Setenv("INGEST_MODE", "fixtures")
	t.Setenv("INGEST_FIXTURES_DIR", "../../fixtures")
	t.Setenv("TICKETMASTER_API_KEY", "")

	run := func() map[string]Counts {
		out := map[string]Counts{}
		for _, name := range []string{"neighborhoods", "ticketmaster", "osm", "overture"} {
			src, err := Lookup(name)
			if err != nil {
				t.Fatal(err)
			}
			c, err := src.Sync(t.Context(), testDeps())
			if err != nil {
				t.Fatalf("%s: %v", name, err)
			}
			out[name] = c
		}
		return out
	}
	first := run()
	if first["neighborhoods"].Inserted != 77 || first["ticketmaster"].Inserted == 0 {
		t.Errorf("first run = %+v", first)
	}
	for q, check := range map[string]func(int) bool{
		`SELECT count(DISTINCT venue_id) FROM shows WHERE starts_at >= now()`:                                       func(n int) bool { return n >= 20 },
		`SELECT count(*) FROM venues`:                                                                               func(n int) bool { return n >= 30 },
		`SELECT count(*) FROM venues WHERE source = 'osm'`:                                                          func(n int) bool { return n >= 5 },
		`SELECT count(*) FROM venues WHERE source = 'overture'`:                                                     func(n int) bool { return n >= 5 },
		`SELECT count(*) FROM (SELECT venue_id FROM venue_sources GROUP BY 1 HAVING count(DISTINCT source) >= 2) x`: func(n int) bool { return n >= 10 },
		`SELECT count(*) FROM places`:                                                                               func(n int) bool { return n >= 30 },
		`SELECT count(DISTINCT category) FROM places`:                                                               func(n int) bool { return n == 4 },
		`SELECT count(*) FROM (SELECT place_id FROM place_sources GROUP BY 1 HAVING count(DISTINCT source) = 2) x`:  func(n int) bool { return n >= 10 },
		`SELECT count(*) FROM neighborhoods`:                                                                        func(n int) bool { return n == 77 },
		`SELECT count(*) FROM shows WHERE status = 'cancelled'`:                                                     func(n int) bool { return n == 1 },
		`SELECT count(*) FROM shows WHERE time_tba`:                                                                 func(n int) bool { return n >= 1 },
		`SELECT count(*) FROM shows WHERE starts_at < now()`:                                                        func(n int) bool { return n == 0 },
		`SELECT count(*) FROM shows WHERE ticket_url IS NULL`:                                                       func(n int) bool { return n == 0 },
	} {
		if n := count(t, q); !check(n) {
			t.Errorf("%s = %d", q, n)
		}
	}

	again := run()
	for name, c := range again {
		if c.Inserted != 0 || c.Updated != 0 {
			t.Errorf("rerun %s = %+v", name, c)
		}
	}
}

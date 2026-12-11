package source

import (
	"encoding/json"
	"fmt"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Mode is INGEST_MODE: "fixtures" (the default) reads committed fixture files,
// "live" calls the real upstream sources.
func Mode() string {
	if m := strings.TrimSpace(os.Getenv("INGEST_MODE")); m != "" {
		return m
	}
	return "fixtures"
}

// FixtureMode reports whether sources read fixtures instead of the network.
func FixtureMode() bool { return Mode() != "live" }

// FixturesDir is where fixture files live (INGEST_FIXTURES_DIR, default /fixtures in
// the image; services/ingestion/fixtures in the repo).
func FixturesDir() string {
	if d := strings.TrimSpace(os.Getenv("INGEST_FIXTURES_DIR")); d != "" {
		return d
	}
	return "/fixtures"
}

// fixturesURL is the base URL of the in-process fixture server.
const fixturesURL = "http://fixtures.invalid"

// fixtureClient is an HTTP client whose requests never leave the process: they are
// answered from the files in dir.
func fixtureClient(dir string) *http.Client {
	return &http.Client{Transport: &fixtureTransport{dir: dir, now: time.Now}}
}

// fixtureTransport serves committed fixture files over an in-process http.RoundTripper.
type fixtureTransport struct {
	// dir is the root fixtures directory on disk.
	dir string
	// now returns the current clock time for shifting fixture event dates.
	now func() time.Time

	// once ensures Ticketmaster fixture events are loaded only once.
	once sync.Once
	// events caches the parsed Ticketmaster fixture events.
	events []map[string]any
	// anchor is the reference timestamp used to rebase fixture event dates.
	anchor time.Time
	// err stores any fixture load error captured inside once.
	err error
}

func (f *fixtureTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	if req.Body != nil {
		_ = req.Body.Close()
	}
	rec := httptest.NewRecorder()
	switch req.URL.Path {
	case "/ticketmaster/events.json":
		f.ticketmaster(rec, req)
	case "/osm":
		f.file(rec, "osm/overpass.json")
	case "/neighborhoods":
		f.file(rec, "neighborhoods/community_areas.geojson")
	default:
		http.NotFound(rec, req)
	}
	resp := rec.Result()
	resp.Request = req
	return resp, nil
}

func (f *fixtureTransport) file(w http.ResponseWriter, name string) {
	b, err := fs.ReadFile(os.DirFS(f.dir), name)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write(b)
}

// ticketmaster answers Discovery /events.json from ticketmaster/events.json. Dates in
// the file are relative to its anchorDate and are moved forward to today, so the seed
// always has upcoming shows. startDateTime, endDateTime, page and size are honoured.
func (f *fixtureTransport) ticketmaster(w http.ResponseWriter, req *http.Request) {
	f.once.Do(f.loadTM)
	if f.err != nil {
		http.Error(w, f.err.Error(), http.StatusInternalServerError)
		return
	}
	q := req.URL.Query()
	start, err1 := time.Parse(time.RFC3339, q.Get("startDateTime"))
	end, err2 := time.Parse(time.RFC3339, q.Get("endDateTime"))
	if err1 != nil || err2 != nil {
		http.Error(w, "startDateTime and endDateTime are required", http.StatusBadRequest)
		return
	}
	size, _ := strconv.Atoi(q.Get("size"))
	if size <= 0 {
		size = 20
	}
	page, _ := strconv.Atoi(q.Get("page"))

	tz, _ := time.LoadLocation("America/Chicago")
	y, m, d := f.now().In(tz).Date()
	shift := int(time.Date(y, m, d, 0, 0, 0, 0, time.UTC).Sub(f.anchor).Hours() / 24)

	type dated struct {
		at time.Time
		ev map[string]any
	}
	var matched []dated
	for _, ev := range f.events {
		shifted, at, err := shiftTMEvent(ev, shift)
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		if !at.Before(start) && !at.After(end) {
			matched = append(matched, dated{at, shifted})
		}
	}
	sort.SliceStable(matched, func(i, j int) bool { return matched[i].at.Before(matched[j].at) })

	resp := map[string]any{"page": map[string]int{
		"size": size, "totalElements": len(matched), "totalPages": (len(matched) + size - 1) / size, "number": page,
	}}
	var events []map[string]any
	for i := page * size; i < len(matched) && i < (page+1)*size; i++ {
		events = append(events, matched[i].ev)
	}
	if len(events) > 0 {
		resp["_embedded"] = map[string]any{"events": events}
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(resp)
}

func (f *fixtureTransport) loadTM() {
	b, err := fs.ReadFile(os.DirFS(f.dir), "ticketmaster/events.json")
	if err != nil {
		f.err = err
		return
	}
	var file struct {
		Fixture struct {
			AnchorDate string `json:"anchorDate"`
		} `json:"_fixture"`
		Embedded struct {
			Events []map[string]any `json:"events"`
		} `json:"_embedded"`
	}
	if err := json.Unmarshal(b, &file); err != nil {
		f.err = fmt.Errorf("ticketmaster fixture: %w", err)
		return
	}
	if f.anchor, err = time.Parse(time.DateOnly, file.Fixture.AnchorDate); err != nil {
		f.err = fmt.Errorf("ticketmaster fixture: anchorDate: %w", err)
		return
	}
	f.events = file.Embedded.Events
}

// shiftTMEvent returns a copy of ev with its start moved by days, and the instant used
// to filter it: dateTime, or local midnight when the time is TBA.
func shiftTMEvent(ev map[string]any, days int) (map[string]any, time.Time, error) {
	b, _ := json.Marshal(ev)
	var out map[string]any
	_ = json.Unmarshal(b, &out)
	dates, _ := out["dates"].(map[string]any)
	start, _ := dates["start"].(map[string]any)
	tzName, _ := dates["timezone"].(string)
	tz, err := time.LoadLocation(tzName)
	if start == nil || err != nil {
		return nil, time.Time{}, fmt.Errorf("ticketmaster fixture %v: bad dates", ev["id"])
	}
	localDate, err := time.ParseInLocation(time.DateOnly, fmt.Sprint(start["localDate"]), tz)
	if err != nil {
		return nil, time.Time{}, fmt.Errorf("ticketmaster fixture %v: %w", ev["id"], err)
	}
	localDate = localDate.AddDate(0, 0, days)
	start["localDate"] = localDate.Format(time.DateOnly)
	at := localDate
	if lt, ok := start["localTime"].(string); ok {
		t, err := time.Parse(time.TimeOnly, lt)
		if err != nil {
			return nil, time.Time{}, fmt.Errorf("ticketmaster fixture %v: %w", ev["id"], err)
		}
		at = time.Date(localDate.Year(), localDate.Month(), localDate.Day(), t.Hour(), t.Minute(), t.Second(), 0, tz)
		start["dateTime"] = at.UTC().Format(time.RFC3339)
	}
	return out, at, nil
}

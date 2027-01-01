package source

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"golang.org/x/time/rate"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/outbox"
)

// Ticketmaster syncs music events for the metro from the Discovery API v2 into venues
// and shows.
//
// Area: the metro's center plus a radius reaching the farthest corner of its bounds, so
// the circle covers the whole metro; venues outside the bounds are skipped. The Chicago
// DMA would also pull in markets outside the metro (it reaches into Indiana and
// Wisconsin), and the metros row is what the rest of the app uses.
//
// Discovery caps deep paging at size*page < 1000, so the window is split into date
// slices and any slice reporting more than 1000 events is halved until it fits.
// Ticketmaster syncs upcoming music venues and shows from the Discovery v2 API.
type Ticketmaster struct {
	// APIKey is the Ticketmaster Discovery API key.
	APIKey string
	// BaseURL is the Discovery API base URL (or local fixture URL).
	BaseURL string
	// HorizonDays is how many days ahead from Now to fetch events.
	HorizonDays int
	// Client is the rate-limited HTTP client used to call Ticketmaster.
	Client *HTTPClient
	// Now is the clock; nil means time.Now.
	Now func() time.Time
	// SliceDays is the initial slice length. Defaults to 7.
	SliceDays int
}

const (
	tmPageSize   = 200
	tmMaxResults = 1000
	tmMusic      = "Music"
)

func init() { Register(ticketmasterFromEnv{}) }

// ticketmasterFromEnv is the registered source; it reads its config when it runs.
type ticketmasterFromEnv struct{}

func (ticketmasterFromEnv) Name() string { return "ticketmaster" }

func (ticketmasterFromEnv) Sync(ctx context.Context, deps Deps) (Counts, error) {
	tm, err := TicketmasterFromEnv()
	if err != nil {
		return Counts{}, err
	}
	return tm.Sync(ctx, deps)
}

// TicketmasterFromEnv builds the source from TICKETMASTER_API_KEY and INGEST_TM_*.
func TicketmasterFromEnv() (*Ticketmaster, error) {
	intEnv := func(key string, def int) (int, error) {
		v := strings.TrimSpace(os.Getenv(key))
		if v == "" {
			return def, nil
		}
		n, err := strconv.Atoi(v)
		if err != nil || n <= 0 {
			return 0, fmt.Errorf("%s: want a positive integer, got %q", key, v)
		}
		return n, nil
	}
	horizon, err := intEnv("INGEST_TM_HORIZON_DAYS", 180)
	if err != nil {
		return nil, err
	}
	budget, err := intEnv("INGEST_TM_CALL_BUDGET", 1000)
	if err != nil {
		return nil, err
	}
	base := strings.TrimSpace(os.Getenv("INGEST_TM_BASE_URL"))
	if base == "" {
		base = "https://app.ticketmaster.com/discovery/v2"
	}
	if FixtureMode() {
		return &Ticketmaster{
			APIKey: "fixtures", BaseURL: fixturesURL + "/ticketmaster", HorizonDays: horizon,
			Client: &HTTPClient{HTTP: fixtureClient(FixturesDir()), Budget: budget, MaxAttempts: 1},
		}, nil
	}
	return &Ticketmaster{
		APIKey:      strings.TrimSpace(os.Getenv("TICKETMASTER_API_KEY")),
		BaseURL:     base,
		HorizonDays: horizon,
		// Default quota is 5 requests/second and 5,000 calls/day.
		Client: &HTTPClient{Limiter: rate.NewLimiter(5, 1), Budget: budget, UserAgent: "audionekt-ingestion"},
	}, nil
}

// Name implements Source.
func (*Ticketmaster) Name() string { return "ticketmaster" }

// Sync implements Source.
func (t *Ticketmaster) Sync(ctx context.Context, deps Deps) (Counts, error) {
	if t.APIKey == "" {
		return Counts{}, fmt.Errorf("TICKETMASTER_API_KEY is not set: %w", ErrSkipped)
	}
	metro, err := LoadMetro(ctx, deps, MetroSlug())
	if err != nil {
		return Counts{}, err
	}
	now := time.Now
	if t.Now != nil {
		now = t.Now
	}
	sliceDays := t.SliceDays
	if sliceDays <= 0 {
		sliceDays = 7
	}

	y, m, d := now().In(metro.Timezone).Date()
	from := time.Date(y, m, d, 0, 0, 0, 0, metro.Timezone).UTC()
	to := from.AddDate(0, 0, t.HorizonDays)

	run := &tmRun{tm: t, deps: deps, metro: metro, venues: map[string]string{}, shows: map[string]bool{}, syncedAt: now().UTC()}
	for start := from; start.Before(to); start = start.AddDate(0, 0, sliceDays) {
		end := start.AddDate(0, 0, sliceDays)
		if end.After(to) {
			end = to
		}
		if err := run.slice(ctx, start, end); err != nil {
			deps.Log.Info("ticketmaster calls", "calls", t.Client.Calls())
			return run.counts, err
		}
	}
	deps.Log.Info("ticketmaster calls", "calls", t.Client.Calls(), "venues", len(run.venues))
	return run.counts, nil
}

// tmRun holds per-run state while paging and upserting Ticketmaster events.
type tmRun struct {
	// tm is the Ticketmaster source configuration for this run.
	tm *Ticketmaster
	// deps provides the Postgres pool and logger.
	deps Deps
	// metro is the target metro being synced.
	metro Metro
	// counts accumulates inserted, updated, unchanged, and skipped row counts.
	counts Counts
	// venues maps Ticketmaster venue ID to Postgres venues.id upserted this run.
	venues map[string]string
	// shows records Ticketmaster event IDs already processed this run.
	shows map[string]bool
	// syncedAt is the single timestamp stamped on rows touched by this run.
	syncedAt time.Time
}

// slice fetches [start, end), halving it while Discovery reports more events than it
// will page through.
func (r *tmRun) slice(ctx context.Context, start, end time.Time) error {
	first, err := r.page(ctx, start, end, 0)
	if err != nil {
		return err
	}
	if first.Page.TotalElements > tmMaxResults && end.Sub(start) > time.Hour {
		mid := start.Add(end.Sub(start) / 2).Truncate(time.Second)
		if err := r.slice(ctx, start, mid); err != nil {
			return err
		}
		return r.slice(ctx, mid, end)
	}
	if first.Page.TotalElements > tmMaxResults {
		r.deps.Log.Warn("ticketmaster slice still over the paging cap; some events are missed",
			"start", start, "end", end, "total", first.Page.TotalElements)
	}
	if err := r.store(ctx, first.Embedded.Events); err != nil {
		return err
	}
	for p := 1; p < first.Page.TotalPages && (p+1)*tmPageSize <= tmMaxResults; p++ {
		resp, err := r.page(ctx, start, end, p)
		if err != nil {
			return err
		}
		if err := r.store(ctx, resp.Embedded.Events); err != nil {
			return err
		}
	}
	return nil
}

func (r *tmRun) page(ctx context.Context, start, end time.Time, page int) (*tmResponse, error) {
	q := url.Values{
		"apikey":             {r.tm.APIKey},
		"classificationName": {tmMusic},
		"latlong":            {fmt.Sprintf("%.4f,%.4f", r.metro.CenterLat, r.metro.CenterLon)},
		"radius":             {strconv.Itoa(int(math.Ceil(r.metro.RadiusMeters / 1609.344)))},
		"unit":               {"miles"},
		"startDateTime":      {start.UTC().Format("2006-01-02T15:04:05Z")},
		// endDateTime is inclusive; stop one second short so slices do not overlap.
		"endDateTime": {end.Add(-time.Second).UTC().Format("2006-01-02T15:04:05Z")},
		"size":        {strconv.Itoa(tmPageSize)},
		"page":        {strconv.Itoa(page)},
		"sort":        {"date,asc"},
	}
	u := strings.TrimRight(r.tm.BaseURL, "/") + "/events.json?" + q.Encode()
	body, err := r.tm.Client.Do(ctx, func(ctx context.Context) (*http.Request, error) {
		return http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	})
	if err != nil {
		return nil, fmt.Errorf("ticketmaster events page %d of %s..%s: %w", page, start.Format(time.DateOnly), end.Format(time.DateOnly), err)
	}
	var resp tmResponse
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, fmt.Errorf("ticketmaster events: decode: %w", err)
	}
	return &resp, nil
}

// store upserts one page of events in a single transaction.
func (r *tmRun) store(ctx context.Context, events []tmEvent) error {
	if len(events) == 0 {
		return nil
	}
	tx, err := r.deps.DB.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	pageVenues := map[string]string{}
	var c Counts
	for _, e := range events {
		if r.shows[e.ID] {
			continue
		}
		r.shows[e.ID] = true
		show, venue, reason := mapTMEvent(e, r.metro)
		if reason != "" {
			r.deps.Log.Debug("ticketmaster event skipped", "event_id", e.ID, "reason", reason)
			c.Skipped++
			continue
		}
		venueID, ok := r.venues[venue.SourceID]
		if !ok {
			venueID, ok = pageVenues[venue.SourceID]
		}
		if !ok {
			var res upsertResult
			venueID, res, err = upsertTMVenue(ctx, tx, venue, r.metro.ID, r.syncedAt)
			if err != nil {
				return fmt.Errorf("venue %s: %w", venue.SourceID, err)
			}
			pageVenues[venue.SourceID] = venueID
			c.add(res)
		}
		res, err := upsertTMShow(ctx, tx, show, venueID, r.syncedAt)
		if err != nil {
			return fmt.Errorf("show %s: %w", show.SourceID, err)
		}
		c.add(res)
	}
	if err := tx.Commit(ctx); err != nil {
		return err
	}
	for k, v := range pageVenues {
		r.venues[k] = v
	}
	r.counts.Add(c)
	return nil
}

// upsertResult classifies whether a Postgres upsert inserted, updated, or left a row unchanged.
type upsertResult int

const (
	resultUnchanged upsertResult = iota
	resultInserted
	resultUpdated
)

func (c *Counts) add(r upsertResult) {
	switch r {
	case resultInserted:
		c.Inserted++
	case resultUpdated:
		c.Updated++
	default:
		c.Unchanged++
	}
}

// tmResponse decodes one page of the Ticketmaster Discovery v2 events response.
type tmResponse struct {
	// Embedded holds the page's event list.
	Embedded struct {
		Events []tmEvent `json:"events"`
	} `json:"_embedded"`
	// Page holds Ticketmaster pagination metadata.
	Page struct {
		Size          int `json:"size"`
		TotalElements int `json:"totalElements"`
		TotalPages    int `json:"totalPages"`
		Number        int `json:"number"`
	} `json:"page"`
}

// tmImage decodes one promotional image entry from Ticketmaster.
type tmImage struct {
	// URL is the image asset URL.
	URL string `json:"url"`
	// Ratio is the aspect-ratio label (for example, "16_9").
	Ratio string `json:"ratio"`
	// Width is the image width in pixels.
	Width int `json:"width"`
	// Height is the image height in pixels.
	Height int `json:"height"`
}

// tmEvent decodes the subset of a Ticketmaster Discovery event used for ingestion.
type tmEvent struct {
	// ID is the Ticketmaster event identifier.
	ID string `json:"id"`
	// Name is the event title.
	Name string `json:"name"`
	// URL is the Ticketmaster event/ticketing page URL.
	URL string `json:"url"`
	// Images lists candidate promotional images for the event.
	Images []tmImage `json:"images"`
	// Dates holds start date/time, timezone, and status code metadata.
	Dates struct {
		Start struct {
			LocalDate      string `json:"localDate"`
			LocalTime      string `json:"localTime"`
			DateTime       string `json:"dateTime"`
			DateTBD        bool   `json:"dateTBD"`
			DateTBA        bool   `json:"dateTBA"`
			TimeTBA        bool   `json:"timeTBA"`
			NoSpecificTime bool   `json:"noSpecificTime"`
		} `json:"start"`
		Timezone string `json:"timezone"`
		Status   struct {
			Code string `json:"code"`
		} `json:"status"`
	} `json:"dates"`
	// Classifications lists segment, genre, and sub-genre tags.
	Classifications []struct {
		Primary  bool    `json:"primary"`
		Segment  tmNamed `json:"segment"`
		Genre    tmNamed `json:"genre"`
		SubGenre tmNamed `json:"subGenre"`
	} `json:"classifications"`
	// Embedded holds the event's venues and billed attractions.
	Embedded struct {
		Venues      []tmVenue `json:"venues"`
		Attractions []tmNamed `json:"attractions"`
	} `json:"_embedded"`
}

// tmNamed decodes a Ticketmaster object carrying only a Name field.
type tmNamed struct {
	// Name is the display name of the city, attraction, segment, or genre.
	Name string `json:"name"`
}

// tmVenue decodes a venue embedded in a Ticketmaster Discovery event.
type tmVenue struct {
	// ID is the Ticketmaster venue identifier.
	ID string `json:"id"`
	// Name is the venue display name.
	Name string `json:"name"`
	// URL is the venue page URL.
	URL string `json:"url"`
	// PostalCode is the venue postal or ZIP code.
	PostalCode string `json:"postalCode"`
	// Timezone is the venue IANA timezone identifier.
	Timezone string `json:"timezone"`
	// Images lists candidate promotional images for the venue.
	Images []tmImage `json:"images"`
	// City holds the venue city name.
	City tmNamed `json:"city"`
	// State holds the venue state or province code.
	State struct {
		StateCode string `json:"stateCode"`
	} `json:"state"`
	// Country holds the venue ISO country code.
	Country struct {
		CountryCode string `json:"countryCode"`
	} `json:"country"`
	// Address holds the street address lines.
	Address struct {
		Line1 string `json:"line1"`
		Line2 string `json:"line2"`
	} `json:"address"`
	// Location holds stringified WGS 84 longitude and latitude coordinates.
	Location *struct {
		Longitude string `json:"longitude"`
		Latitude  string `json:"latitude"`
	} `json:"location"`
}

// venueRow is a normalized venue record ready to upsert into Postgres.
type venueRow struct {
	// SourceID and Name identify the Ticketmaster venue and its display name.
	SourceID, Name string
	// Line1, Line2, City, State, PostalCode, Country, URL, and Image hold optional venue metadata.
	Line1, Line2, City, State, PostalCode, Country, URL, Image *string
	// Lat and Lon are the venue coordinates in WGS 84 degrees.
	Lat, Lon float64
}

// showRow is a normalized show record ready to upsert into Postgres.
type showRow struct {
	// SourceID, Name, Timezone, and Status hold required show identifiers and status.
	SourceID, Name, Timezone, Status string
	// StartsAt is the show start instant in UTC.
	StartsAt time.Time
	// LocalDate is the calendar date of the show in its local timezone.
	LocalDate time.Time
	// TimeTBA is true when only the local date is known.
	TimeTBA bool
	// Genre, SubGenre, TicketURL, and Image hold optional show metadata.
	Genre, SubGenre, TicketURL, Image *string
	// Performers lists billed performer names in order.
	Performers []string
}

// mapTMEvent maps an event to rows, or returns why it was skipped.
func mapTMEvent(e tmEvent, metro Metro) (showRow, venueRow, string) {
	if len(e.Embedded.Venues) == 0 {
		return showRow{}, venueRow{}, "no venue"
	}
	v := e.Embedded.Venues[0]
	if v.ID == "" {
		return showRow{}, venueRow{}, "venue has no id"
	}
	if v.Location == nil {
		return showRow{}, venueRow{}, "venue has no coordinates"
	}
	lat, errLat := strconv.ParseFloat(v.Location.Latitude, 64)
	lon, errLon := strconv.ParseFloat(v.Location.Longitude, 64)
	if errLat != nil || errLon != nil || (lat == 0 && lon == 0) {
		return showRow{}, venueRow{}, "venue has no coordinates"
	}
	if !metro.Contains(lat, lon) {
		return showRow{}, venueRow{}, "venue outside the metro"
	}

	tzName := firstNonEmpty(e.Dates.Timezone, v.Timezone)
	tz := metro.Timezone
	if tzName != "" {
		if loc, err := time.LoadLocation(tzName); err == nil {
			tz = loc
		}
	}
	start := e.Dates.Start
	if start.LocalDate == "" || start.DateTBD || start.DateTBA {
		return showRow{}, venueRow{}, "no date"
	}
	localDate, err := time.Parse(time.DateOnly, start.LocalDate)
	if err != nil {
		return showRow{}, venueRow{}, "bad localDate"
	}
	show := showRow{
		SourceID:   e.ID,
		Name:       e.Name,
		Timezone:   tz.String(),
		Status:     tmStatus(e.Dates.Status.Code),
		LocalDate:  localDate,
		TicketURL:  optional(e.URL),
		Image:      optional(bestImage(e.Images)),
		Performers: []string{},
	}
	switch {
	case start.DateTime != "" && !start.TimeTBA && !start.NoSpecificTime:
		if show.StartsAt, err = time.Parse(time.RFC3339, start.DateTime); err != nil {
			return showRow{}, venueRow{}, "bad dateTime"
		}
	case start.LocalTime != "" && !start.TimeTBA && !start.NoSpecificTime:
		lt, err := time.ParseInLocation(time.DateOnly+" 15:04:05", start.LocalDate+" "+start.LocalTime, tz)
		if err != nil {
			return showRow{}, venueRow{}, "bad localTime"
		}
		show.StartsAt = lt
	default:
		// Date known, time not yet: local midnight, flagged TBA.
		show.StartsAt = time.Date(localDate.Year(), localDate.Month(), localDate.Day(), 0, 0, 0, 0, tz)
		show.TimeTBA = true
	}
	show.StartsAt = show.StartsAt.UTC()

	for _, c := range e.Classifications {
		if c.Primary || show.Genre == nil {
			show.Genre, show.SubGenre = definedName(c.Genre.Name), definedName(c.SubGenre.Name)
		}
	}
	for _, a := range e.Embedded.Attractions {
		if a.Name != "" {
			show.Performers = append(show.Performers, a.Name)
		}
	}

	venue := venueRow{
		SourceID:   v.ID,
		Name:       firstNonEmpty(v.Name, "Unknown venue"),
		Line1:      optional(v.Address.Line1),
		Line2:      optional(v.Address.Line2),
		City:       optional(v.City.Name),
		State:      optional(v.State.StateCode),
		PostalCode: optional(v.PostalCode),
		Country:    optional(v.Country.CountryCode),
		URL:        optional(v.URL),
		Image:      optional(bestImage(v.Images)),
		Lat:        lat,
		Lon:        lon,
	}
	return show, venue, ""
}

// tmStatus maps Discovery's dates.status.code to shows.status.
func tmStatus(code string) string {
	switch strings.ToLower(code) {
	case "cancelled", "canceled":
		return "cancelled"
	case "postponed":
		return "postponed"
	case "rescheduled":
		return "rescheduled"
	default: // onsale, offsale and anything new still describe a scheduled show.
		return "scheduled"
	}
}

// bestImage keeps one image: the widest 16:9, else the widest of any ratio.
func bestImage(imgs []tmImage) string {
	var best tmImage
	for _, img := range imgs {
		better := img.Width > best.Width
		if (img.Ratio == "16_9") != (best.Ratio == "16_9") {
			better = img.Ratio == "16_9" || best.URL == ""
		}
		if img.URL != "" && better {
			best = img
		}
	}
	return best.URL
}

func definedName(s string) *string {
	if s == "" || s == "Undefined" {
		return nil
	}
	return &s
}

func optional(s string) *string {
	if s = strings.TrimSpace(s); s == "" {
		return nil
	}
	return &s
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if v != "" {
			return v
		}
	}
	return ""
}

// upsertTMVenue upserts by (source, source_id). updated_at only moves when a column
// actually changed, which is how the result tells updated from unchanged.
func upsertTMVenue(ctx context.Context, tx pgx.Tx, v venueRow, metroID string, syncedAt time.Time) (string, upsertResult, error) {
	var id string
	var inserted, changed bool
	err := tx.QueryRow(ctx, `
		INSERT INTO venues (name, address_line1, address_line2, city, state, postal_code, country,
		                    location, metro_id, url, image_url, source, source_id, last_synced_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7, ST_SetSRID(ST_MakePoint($8, $9), 4326)::geography,
		        $10, $11, $12, 'ticketmaster', $13, $14)
		ON CONFLICT (source, source_id) DO UPDATE SET
		    name = EXCLUDED.name, address_line1 = EXCLUDED.address_line1, address_line2 = EXCLUDED.address_line2,
		    city = EXCLUDED.city, state = EXCLUDED.state, postal_code = EXCLUDED.postal_code,
		    country = EXCLUDED.country, location = EXCLUDED.location, metro_id = EXCLUDED.metro_id,
		    url = EXCLUDED.url, image_url = EXCLUDED.image_url, last_synced_at = EXCLUDED.last_synced_at,
		    updated_at = CASE WHEN
		        (venues.name, venues.address_line1, venues.address_line2, venues.city, venues.state,
		         venues.postal_code, venues.country, venues.location::text, venues.metro_id, venues.url, venues.image_url)
		        IS DISTINCT FROM
		        (EXCLUDED.name, EXCLUDED.address_line1, EXCLUDED.address_line2, EXCLUDED.city, EXCLUDED.state,
		         EXCLUDED.postal_code, EXCLUDED.country, EXCLUDED.location::text, EXCLUDED.metro_id, EXCLUDED.url, EXCLUDED.image_url)
		        THEN now() ELSE venues.updated_at END
		RETURNING id, xmax = 0, updated_at = now()`,
		v.Name, v.Line1, v.Line2, v.City, v.State, v.PostalCode, v.Country, v.Lon, v.Lat,
		metroID, v.URL, v.Image, v.SourceID, syncedAt,
	).Scan(&id, &inserted, &changed)
	if err != nil {
		return "", resultUnchanged, err
	}
	if _, err := tx.Exec(ctx, `
		INSERT INTO venue_sources (venue_id, source, source_id, license, attribution, raw, last_synced_at)
		VALUES ($1, 'ticketmaster', $2, 'Ticketmaster Terms of Use', 'Ticketmaster', '{}'::jsonb, $3)
		ON CONFLICT (source, source_id) DO UPDATE SET
		    last_synced_at = EXCLUDED.last_synced_at`,
		id, v.SourceID, syncedAt,
	); err != nil {
		return "", resultUnchanged, fmt.Errorf("upsert venue_sources: %w", err)
	}
	return id, result(inserted, changed), nil
}

// upsertTMShow upserts one show and, in the same transaction, writes its show.* event to the
// outbox when it was created or its status or start time changed.
func upsertTMShow(ctx context.Context, tx pgx.Tx, s showRow, venueID string, syncedAt time.Time) (upsertResult, error) {
	var showID string
	var inserted, changed bool
	var oldStatus *string
	var oldStartsAt *time.Time
	err := tx.QueryRow(ctx, `
		WITH old AS (SELECT status, starts_at FROM shows WHERE source = 'ticketmaster' AND source_id = $13)
		INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, time_tba, status, genre, sub_genre,
		                   performers, ticket_url, image_url, source, source_id, last_synced_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, 'ticketmaster', $13, $14)
		ON CONFLICT (source, source_id) DO UPDATE SET
		    venue_id = EXCLUDED.venue_id, name = EXCLUDED.name, starts_at = EXCLUDED.starts_at,
		    local_date = EXCLUDED.local_date, timezone = EXCLUDED.timezone, time_tba = EXCLUDED.time_tba,
		    status = EXCLUDED.status, genre = EXCLUDED.genre, sub_genre = EXCLUDED.sub_genre,
		    performers = EXCLUDED.performers, ticket_url = EXCLUDED.ticket_url, image_url = EXCLUDED.image_url,
		    last_synced_at = EXCLUDED.last_synced_at,
		    updated_at = CASE WHEN
		        (shows.venue_id, shows.name, shows.starts_at, shows.local_date, shows.timezone, shows.time_tba,
		         shows.status, shows.genre, shows.sub_genre, shows.performers, shows.ticket_url, shows.image_url)
		        IS DISTINCT FROM
		        (EXCLUDED.venue_id, EXCLUDED.name, EXCLUDED.starts_at, EXCLUDED.local_date, EXCLUDED.timezone, EXCLUDED.time_tba,
		         EXCLUDED.status, EXCLUDED.genre, EXCLUDED.sub_genre, EXCLUDED.performers, EXCLUDED.ticket_url, EXCLUDED.image_url)
		        THEN now() ELSE shows.updated_at END
		RETURNING shows.id, xmax = 0, updated_at = now(), (SELECT status FROM old), (SELECT starts_at FROM old)`,
		venueID, s.Name, s.StartsAt, s.LocalDate, s.Timezone, s.TimeTBA, s.Status, s.Genre, s.SubGenre,
		s.Performers, s.TicketURL, s.Image, s.SourceID, syncedAt,
	).Scan(&showID, &inserted, &changed, &oldStatus, &oldStartsAt)
	if err != nil {
		return resultUnchanged, err
	}
	res := result(inserted, changed)
	if res == resultUnchanged {
		return res, nil
	}
	var before *outbox.ShowState
	if !inserted && oldStatus != nil && oldStartsAt != nil {
		before = &outbox.ShowState{Status: *oldStatus, StartsAt: *oldStartsAt}
	}
	after := outbox.ShowState{Status: s.Status, StartsAt: s.StartsAt}
	if eventType, data, ok := outbox.ShowEvent(showID, &venueID, "ticketmaster", before, after); ok {
		if err := outbox.Write(ctx, tx, eventType, syncedAt, data); err != nil {
			return resultUnchanged, fmt.Errorf("outbox: %w", err)
		}
	}
	return res, nil
}

func result(inserted, changed bool) upsertResult {
	switch {
	case inserted:
		return resultInserted
	case changed:
		return resultUpdated
	default:
		return resultUnchanged
	}
}

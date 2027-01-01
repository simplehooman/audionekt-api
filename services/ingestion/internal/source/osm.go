package source

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"
)

// OSMTags is the reviewed mapping from OpenStreetMap tags to place categories. Checked
// against the OSM wiki:
//   - shop=music: "A store that primarily sells recorded music"
//   - shop=musical_instrument: "Shop selling musical instruments"
//   - amenity=studio + studio=audio: the wiki's documented value for a recording
//     studio. studio=music and studio=recording are rarer variants with the same
//     meaning (taginfo).
//   - amenity=rehearsal_studio: "A facility that offers rehearsal rooms for musicians".
//     studio=musical_instrument_practice and studio=rehearsal are rarer variants.
//
// studio=radio, television and video are broadcast or film studios and are not mapped.
var OSMTags = []OSMTag{
	{Key: "shop", Value: "music", Category: "record_store"},
	{Key: "shop", Value: "musical_instrument", Category: "instrument_store"},
	{Key: "amenity", Value: "studio", Studio: []string{"audio", "music", "recording"}, Category: "recording_studio"},
	{Key: "amenity", Value: "studio", Studio: []string{"musical_instrument_practice", "rehearsal"}, Category: "rehearsal_space"},
	{Key: "amenity", Value: "rehearsal_studio", Category: "rehearsal_space"},
}

// OSMTag maps Key=Value (and, if set, one of the studio=* values) to a category.
type OSMTag struct {
	// Key and Value are the required OpenStreetMap tag key and value.
	Key, Value string
	// Studio optionally restricts the match to specific `studio=*` sub-tag values.
	Studio []string
	// Category is the normalized Audionekt place category assigned on match.
	Category string
}

// OSMVenueTag maps Key=Value (and, if RequireLiveMusic is set, live_music=yes or
// music=live) to a music venue.
type OSMVenueTag struct {
	// Key and Value are the required OpenStreetMap tag key and value.
	Key, Value string
	// RequireLiveMusic restricts the match to elements tagged live_music=yes or music=live.
	RequireLiveMusic bool
}

// OSMVenueTags is the reviewed mapping from OpenStreetMap tags to music venues.
// Checked against the OSM wiki:
//   - amenity=music_venue: dedicated live music venue (approved OSM tag).
//   - amenity=concert_hall: concert hall for live musical performances.
//   - amenity=nightclub, amenity=bar, amenity=pub: mapped only when explicitly tagged
//     live_music=yes or music=live so ordinary bars and clubs are excluded.
var OSMVenueTags = []OSMVenueTag{
	{Key: "amenity", Value: "music_venue"},
	{Key: "amenity", Value: "concert_hall"},
	{Key: "amenity", Value: "nightclub", RequireLiveMusic: true},
	{Key: "amenity", Value: "bar", RequireLiveMusic: true},
	{Key: "amenity", Value: "pub", RequireLiveMusic: true},
}

const (
	osmLicense     = "ODbL-1.0"
	osmAttribution = "© OpenStreetMap contributors"
)

// OSM syncs music places inside the metro bounds from the Overpass API: one bounded
// query per run, matched into places through UpsertPlace.
type OSM struct {
	// Endpoint is the Overpass API interpreter URL.
	Endpoint string
	// Client is the rate-limited HTTP client used to call Overpass.
	Client *HTTPClient
	// Match configures deduplication against existing places.
	Match MatchConfig
	// Now returns the sync timestamp; nil defaults to time.Now.
	Now func() time.Time
}

func init() { Register(osmFromEnv{}) }

// osmFromEnv is the registered OSM source that reads config from the environment on Sync.
type osmFromEnv struct{}

func (osmFromEnv) Name() string { return "osm" }

func (osmFromEnv) Sync(ctx context.Context, deps Deps) (Counts, error) {
	o, err := OSMFromEnv()
	if err != nil {
		return Counts{}, err
	}
	return o.Sync(ctx, deps)
}

// UserAgent identifies us to public APIs, as the Overpass usage policy asks.
const UserAgent = "audionekt-ingestion/1 (+https://github.com/simplehooman/audionekt-api)"

// OSMFromEnv builds the source from INGEST_OSM_OVERPASS_URL and INGEST_MATCH_*.
func OSMFromEnv() (*OSM, error) {
	match, err := MatchConfigFromEnv()
	if err != nil {
		return nil, err
	}
	if FixtureMode() {
		return &OSM{
			Endpoint: fixturesURL + "/osm",
			Client:   &HTTPClient{HTTP: fixtureClient(FixturesDir()), MaxAttempts: 1, UserAgent: UserAgent},
			Match:    match,
		}, nil
	}
	endpoint := strings.TrimSpace(os.Getenv("INGEST_OSM_OVERPASS_URL"))
	if endpoint == "" {
		endpoint = "https://overpass-api.de/api/interpreter"
	}
	return &OSM{
		Endpoint: endpoint,
		// One query; the budget only leaves room for retries on 429/504.
		Client: &HTTPClient{
			HTTP: &http.Client{Timeout: 5 * time.Minute}, Budget: 4, MaxAttempts: 4,
			BaseBackoff: 30 * time.Second, UserAgent: UserAgent,
		},
		Match: match,
	}, nil
}

// Name implements Source.
func (*OSM) Name() string { return "osm" }

// OverpassQuery is the single query a run sends, bounded by the metro's bbox.
func OverpassQuery(m Metro) string {
	var b strings.Builder
	fmt.Fprintf(&b, "[out:json][timeout:180][bbox:%.5f,%.5f,%.5f,%.5f];\n(\n", m.MinLat, m.MinLon, m.MaxLat, m.MaxLon)
	for _, t := range OSMTags {
		if len(t.Studio) > 0 {
			fmt.Fprintf(&b, "  nwr[%q=%q][\"studio\"~\"^(%s)$\"];\n", t.Key, t.Value, strings.Join(t.Studio, "|"))
		} else {
			fmt.Fprintf(&b, "  nwr[%q=%q];\n", t.Key, t.Value)
		}
	}
	for _, t := range OSMVenueTags {
		if t.RequireLiveMusic {
			fmt.Fprintf(&b, "  nwr[%q=%q][\"live_music\"=\"yes\"];\n", t.Key, t.Value)
			fmt.Fprintf(&b, "  nwr[%q=%q][\"music\"=\"live\"];\n", t.Key, t.Value)
		} else {
			fmt.Fprintf(&b, "  nwr[%q=%q];\n", t.Key, t.Value)
		}
	}
	b.WriteString(");\nout center tags;\n")
	return b.String()
}

// Sync implements Source.
func (o *OSM) Sync(ctx context.Context, deps Deps) (Counts, error) {
	metro, err := LoadMetro(ctx, deps, MetroSlug())
	if err != nil {
		return Counts{}, err
	}
	query := OverpassQuery(metro)
	body, err := o.Client.Do(ctx, func(ctx context.Context) (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, o.Endpoint,
			strings.NewReader(url.Values{"data": {query}}.Encode()))
		if err == nil {
			req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		}
		return req, err
	})
	if err != nil {
		return Counts{}, fmt.Errorf("overpass: %w", err)
	}
	var resp overpassResponse
	if err := json.Unmarshal(body, &resp); err != nil {
		return Counts{}, fmt.Errorf("overpass: decode: %w", err)
	}
	// Overpass reports query timeouts and memory errors as a 200 with a remark.
	if strings.Contains(resp.Remark, "error") {
		return Counts{}, fmt.Errorf("overpass: %s", resp.Remark)
	}

	now := time.Now
	if o.Now != nil {
		now = o.Now
	}
	syncedAt := now().UTC()
	tx, err := deps.DB.Begin(ctx)
	if err != nil {
		return Counts{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var counts Counts
	newPlaces, newVenues := 0, 0
	for _, raw := range resp.Elements {
		var el osmElement
		if err := json.Unmarshal(raw, &el); err != nil {
			return counts, fmt.Errorf("overpass: decode element: %w", err)
		}
		if osmCategory(el.Tags) != "" {
			rec, reason := mapOSMElement(el, raw)
			if reason == "" && !metro.Contains(rec.Lat, rec.Lon) {
				reason = "outside the metro"
			}
			if reason != "" {
				deps.Log.Debug("osm element skipped", "element", el.Type+"/"+fmt.Sprint(el.ID), "reason", reason)
				counts.Skipped++
				continue
			}
			out, err := UpsertPlace(ctx, tx, metro.ID, rec, o.Match, syncedAt)
			if err != nil {
				return counts, fmt.Errorf("%s: %w", rec.SourceID, err)
			}
			counts.add(out.Result)
			if out.NewPlace {
				newPlaces++
			}
			continue
		}
		if isOSMVenue(el.Tags) {
			rec, reason := mapOSMVenue(el, raw)
			if reason == "" && !metro.Contains(rec.Lat, rec.Lon) {
				reason = "outside the metro"
			}
			if reason != "" {
				deps.Log.Debug("osm element skipped", "element", el.Type+"/"+fmt.Sprint(el.ID), "reason", reason)
				counts.Skipped++
				continue
			}
			out, err := UpsertVenue(ctx, tx, metro.ID, rec, o.Match, syncedAt)
			if err != nil {
				return counts, fmt.Errorf("%s: %w", rec.SourceID, err)
			}
			counts.add(out.Result)
			if out.NewVenue {
				newVenues++
			}
			continue
		}
		deps.Log.Debug("osm element skipped", "element", el.Type+"/"+fmt.Sprint(el.ID), "reason", "no mapped tag")
		counts.Skipped++
	}
	if err := tx.Commit(ctx); err != nil {
		return Counts{}, err
	}
	deps.Log.Info("osm sync", "elements", len(resp.Elements), "new_places", newPlaces, "new_venues", newVenues)
	return counts, nil
}

// overpassResponse decodes the top-level JSON payload returned by the Overpass API.
type overpassResponse struct {
	// Remark carries server-side warnings or timeout notices from Overpass.
	Remark string `json:"remark"`
	// Elements holds the raw JSON for each returned OSM node, way, or relation.
	Elements []json.RawMessage `json:"elements"`
}

// osmElement decodes the fields used from one Overpass element.
type osmElement struct {
	// Type is the OSM element kind ("node", "way", or "relation").
	Type string `json:"type"`
	// ID is the numeric OpenStreetMap element identifier.
	ID int64 `json:"id"`
	// Lat is the node latitude in WGS 84 degrees, when present.
	Lat *float64 `json:"lat"`
	// Lon is the node longitude in WGS 84 degrees, when present.
	Lon *float64 `json:"lon"`
	// Center holds the computed centroid for ways and relations.
	Center *struct {
		Lat float64 `json:"lat"`
		Lon float64 `json:"lon"`
	} `json:"center"`
	// Tags maps OSM tag keys to their string values.
	Tags map[string]string `json:"tags"`
}

// osmCategory returns the category for an element's tags, or "".
func osmCategory(tags map[string]string) string {
	for _, t := range OSMTags {
		if tags[t.Key] != t.Value {
			continue
		}
		if len(t.Studio) == 0 {
			return t.Category
		}
		for _, s := range t.Studio {
			if tags["studio"] == s {
				return t.Category
			}
		}
	}
	return ""
}

// isOSMVenue reports whether an element's tags match a mapped music venue tag.
func isOSMVenue(tags map[string]string) bool {
	hasLiveMusic := tags["live_music"] == "yes" || tags["music"] == "live"
	for _, t := range OSMVenueTags {
		if tags[t.Key] != t.Value {
			continue
		}
		if !t.RequireLiveMusic || hasLiveMusic {
			return true
		}
	}
	return false
}

// mapOSMVenue maps a node, or a way/relation by its center, to a VenueRecord.
func mapOSMVenue(el osmElement, raw json.RawMessage) (VenueRecord, string) {
	if !isOSMVenue(el.Tags) {
		return VenueRecord{}, "no mapped tag"
	}
	name := strings.TrimSpace(el.Tags["name"])
	if name == "" {
		return VenueRecord{}, "no name"
	}
	var lat, lon float64
	switch {
	case el.Lat != nil && el.Lon != nil:
		lat, lon = *el.Lat, *el.Lon
	case el.Center != nil:
		lat, lon = el.Center.Lat, el.Center.Lon
	default:
		return VenueRecord{}, "no coordinates"
	}
	tag := func(keys ...string) *string {
		for _, k := range keys {
			if v := optional(el.Tags[k]); v != nil {
				return v
			}
		}
		return nil
	}
	var line1 *string
	if street := el.Tags["addr:street"]; street != "" {
		line1 = optional(strings.TrimSpace(el.Tags["addr:housenumber"] + " " + street))
	}
	return VenueRecord{
		Source:      "osm",
		SourceID:    fmt.Sprintf("%s/%d", el.Type, el.ID),
		Name:        name,
		Lat:         lat,
		Lon:         lon,
		Line1:       line1,
		Line2:       tag("addr:unit"),
		City:        tag("addr:city"),
		State:       tag("addr:state"),
		PostalCode:  tag("addr:postcode"),
		Country:     tag("addr:country"),
		URL:         tag("website", "contact:website", "url"),
		License:     osmLicense,
		Attribution: osmAttribution,
		Raw:         raw,
	}, ""
}

// mapOSMElement maps a node, or a way/relation by its center, to a record.
func mapOSMElement(el osmElement, raw json.RawMessage) (PlaceRecord, string) {
	category := osmCategory(el.Tags)
	if category == "" {
		return PlaceRecord{}, "no mapped tag"
	}
	name := strings.TrimSpace(el.Tags["name"])
	if name == "" {
		return PlaceRecord{}, "no name"
	}
	var lat, lon float64
	switch {
	case el.Lat != nil && el.Lon != nil:
		lat, lon = *el.Lat, *el.Lon
	case el.Center != nil:
		lat, lon = el.Center.Lat, el.Center.Lon
	default:
		return PlaceRecord{}, "no coordinates"
	}
	tag := func(keys ...string) *string {
		for _, k := range keys {
			if v := optional(el.Tags[k]); v != nil {
				return v
			}
		}
		return nil
	}
	var line1 *string
	if street := el.Tags["addr:street"]; street != "" {
		line1 = optional(strings.TrimSpace(el.Tags["addr:housenumber"] + " " + street))
	}
	return PlaceRecord{
		Source:      "osm",
		SourceID:    fmt.Sprintf("%s/%d", el.Type, el.ID),
		Name:        name,
		Category:    category,
		Lat:         lat,
		Lon:         lon,
		Line1:       line1,
		Line2:       tag("addr:unit"),
		City:        tag("addr:city"),
		State:       tag("addr:state"),
		PostalCode:  tag("addr:postcode"),
		Country:     tag("addr:country"),
		Website:     tag("website", "contact:website", "url"),
		Phone:       tag("phone", "contact:phone"),
		License:     osmLicense,
		Attribution: osmAttribution,
		Raw:         raw,
	}, ""
}

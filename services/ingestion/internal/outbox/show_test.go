package outbox

import (
	"encoding/json"
	"strings"
	"testing"
	"time"

	"github.com/simplehooman/audionekt-api/services/ingestion/internal/eventschema"
)

var (
	at    = time.Date(2027, 1, 17, 2, 0, 0, 0, time.UTC)
	later = at.Add(90 * time.Minute)
	venue = "6f1c0d64-0a54-4c55-9b8e-2a3f1c6f3c11"
	show  = "1b7e8c55-3c0e-4f1e-8a0e-4ad8f7f1e2b9"
)

func TestShowEvent(t *testing.T) {
	for name, tc := range map[string]struct {
		before  *ShowState
		after   ShowState
		want    string
		changes string
	}{
		"created":          {nil, ShowState{"scheduled", at}, ShowCreatedType, ""},
		"status":           {&ShowState{"scheduled", at}, ShowState{"postponed", at}, ShowUpdatedType, `{"status":{"from":"scheduled","to":"postponed"}}`},
		"time":             {&ShowState{"scheduled", at}, ShowState{"scheduled", later}, ShowUpdatedType, `{"starts_at":{"from":"2027-01-17T02:00:00Z","to":"2027-01-17T03:30:00Z"}}`},
		"both":             {&ShowState{"scheduled", at}, ShowState{"rescheduled", later}, ShowUpdatedType, `{"status":{"from":"scheduled","to":"rescheduled"},"starts_at":{"from":"2027-01-17T02:00:00Z","to":"2027-01-17T03:30:00Z"}}`},
		"cancelled":        {&ShowState{"scheduled", at}, ShowState{"cancelled", at}, ShowCancelledType, `{"status":{"from":"scheduled","to":"cancelled"}}`},
		"cancelled+time":   {&ShowState{"postponed", at}, ShowState{"cancelled", later}, ShowCancelledType, `{"status":{"from":"postponed","to":"cancelled"},"starts_at":{"from":"2027-01-17T02:00:00Z","to":"2027-01-17T03:30:00Z"}}`},
		"uncancelled":      {&ShowState{"cancelled", at}, ShowState{"scheduled", at}, ShowUpdatedType, `{"status":{"from":"cancelled","to":"scheduled"}}`},
		"cancelled, moved": {&ShowState{"cancelled", at}, ShowState{"cancelled", later}, ShowUpdatedType, `{"starts_at":{"from":"2027-01-17T02:00:00Z","to":"2027-01-17T03:30:00Z"}}`},
		"same instant":     {&ShowState{"scheduled", at}, ShowState{"scheduled", at.In(time.FixedZone("CST", -6*3600))}, "", ""},
	} {
		t.Run(name, func(t *testing.T) {
			typ, data, ok := ShowEvent(show, &venue, "ticketmaster", tc.before, tc.after)
			if typ != tc.want || ok != (tc.want != "") {
				t.Fatalf("type = %q, ok = %v; want %q", typ, ok, tc.want)
			}
			if changed, isChange := data.(ShowChanged); isChange {
				got, _ := json.Marshal(changed.Changes)
				if string(got) != tc.changes {
					t.Errorf("changes = %s, want %s", got, tc.changes)
				}
			}
		})
	}
}

// TestEventsMatchSchemas writes every kind of show event and validates the stored envelope
// against packages/contracts/events.
func TestEventsMatchSchemas(t *testing.T) {
	db.Truncate(t, "ingestion_outbox")
	for _, c := range []struct {
		before *ShowState
		after  ShowState
	}{
		{nil, ShowState{"scheduled", at}},
		{&ShowState{"scheduled", at}, ShowState{"postponed", at}},
		{&ShowState{"scheduled", at}, ShowState{"scheduled", later}},
		{&ShowState{"scheduled", at}, ShowState{"cancelled", later}},
	} {
		typ, data, _ := ShowEvent(show, &venue, "ticketmaster", c.before, c.after)
		if err := Write(t.Context(), db.Pool, typ, at, data); err != nil {
			t.Fatal(err)
		}
	}
	// A venueless show (venue_id is nullable) is valid too.
	if err := Write(t.Context(), db.Pool, ShowCreatedType, at, ShowCreated{ShowID: show, Source: "ticketmaster", Status: "scheduled", StartsAt: at}); err != nil {
		t.Fatal(err)
	}

	rows, err := db.Pool.Query(t.Context(), `SELECT id::text, type, payload FROM ingestion_outbox ORDER BY created_at, id`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var types []string
	for rows.Next() {
		var id, typ string
		var payload []byte
		if err := rows.Scan(&id, &typ, &payload); err != nil {
			t.Fatal(err)
		}
		eventschema.Validate(t, payload)
		var env struct {
			ID, Type, Producer string
		}
		_ = json.Unmarshal(payload, &env)
		if env.ID != id || env.Type != typ || env.Producer != "ingestion" {
			t.Errorf("row %s/%s holds envelope %+v", id, typ, env)
		}
		for _, field := range []string{"lat", "lon", "lng", "location", "geom", "point", "address"} {
			if strings.Contains(string(payload), `"`+field) {
				t.Errorf("%s carries a location field %q: %s", typ, field, payload)
			}
		}
		types = append(types, typ)
	}
	if strings.Join(types, ",") != "show.created,show.updated,show.updated,show.cancelled,show.created" {
		t.Errorf("types in order = %v", types)
	}
}

package delivery

import (
	"bytes"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/santhosh-tekuri/jsonschema/v6"
)

const validEvent = `{
  "id": "8b0f7a4e-3b8e-4c1e-9a54-0c0f7d1e2a11", "type": "notification.created", "version": 1,
  "occurred_at": "2026-12-12T16:00:00.123Z", "producer": "core-api",
  "data": {
    "notification_id": "5b3e1c0a-1f6d-4e7a-8c2b-9d0e1f2a3b4c", "user_id": "0f1e2d3c-4b5a-4968-8776-655443322110",
    "kind": "friend_requested", "created_at": "2026-12-12T16:00:00Z",
    "summary": {"actor_id": "11111111-2222-4333-8444-555555555555", "actor_handle": "arun"}
  }
}`

// edit returns validEvent with fn applied to its decoded form.
func edit(t *testing.T, fn func(e map[string]any)) string {
	t.Helper()
	var e map[string]any
	if err := json.Unmarshal([]byte(validEvent), &e); err != nil {
		t.Fatal(err)
	}
	fn(e)
	b, _ := json.Marshal(e)
	return string(b)
}

func data(e map[string]any) map[string]any    { return e["data"].(map[string]any) }
func summary(e map[string]any) map[string]any { return data(e)["summary"].(map[string]any) }

func schema(t *testing.T) *jsonschema.Schema {
	t.Helper()
	dir, _ := os.Getwd()
	for {
		if _, err := os.Stat(filepath.Join(dir, "go.work")); err == nil {
			break
		}
		if parent := filepath.Dir(dir); parent != dir {
			dir = parent
		} else {
			t.Fatal(errors.New("go.work not found"))
		}
	}
	c := jsonschema.NewCompiler()
	c.AssertFormat()
	files, _ := filepath.Glob(filepath.Join(dir, "packages", "contracts", "events", "*.json"))
	for _, f := range files {
		raw, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		doc, err := jsonschema.UnmarshalJSON(bytes.NewReader(raw))
		if err != nil {
			t.Fatal(err)
		}
		if err := c.AddResource("https://audionekt.com/contracts/events/"+filepath.Base(f), doc); err != nil {
			t.Fatal(err)
		}
	}
	s, err := c.Compile("https://audionekt.com/contracts/events/notification.created.v1.json")
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// TestParseAgreesWithTheSchema checks Parse accepts exactly what
// packages/contracts/events/notification.created.v1.json accepts.
func TestParseAgreesWithTheSchema(t *testing.T) {
	s := schema(t)
	cases := map[string]string{
		"valid": validEvent,
		"show kind": edit(t, func(e map[string]any) {
			data(e)["kind"] = "show_cancelled"
			data(e)["summary"] = map[string]any{"show_id": "11111111-2222-4333-8444-555555555555", "show_name": "Wilco"}
		}),
		"unknown kind":     edit(t, func(e map[string]any) { data(e)["kind"] = "listing_sold" }),
		"empty summary":    edit(t, func(e map[string]any) { data(e)["summary"] = map[string]any{} }),
		"ingestion":        edit(t, func(e map[string]any) { e["producer"] = "ingestion" }),
		"not json":         `{"id":`,
		"no user":          edit(t, func(e map[string]any) { delete(data(e), "user_id") }),
		"bad user":         edit(t, func(e map[string]any) { data(e)["user_id"] = "user-1" }),
		"no summary":       edit(t, func(e map[string]any) { delete(data(e), "summary") }),
		"location":         edit(t, func(e map[string]any) { summary(e)["lat"] = 41.9 }),
		"extra data":       edit(t, func(e map[string]any) { data(e)["email"] = "a@b.c" }),
		"extra envelope":   edit(t, func(e map[string]any) { e["trace"] = "x" }),
		"other type":       edit(t, func(e map[string]any) { e["type"] = "show.updated" }),
		"version 2":        edit(t, func(e map[string]any) { e["version"] = 2 }),
		"bad producer":     edit(t, func(e map[string]any) { e["producer"] = "bff" }),
		"bad time":         edit(t, func(e map[string]any) { data(e)["created_at"] = "yesterday" }),
		"bad kind":         edit(t, func(e map[string]any) { data(e)["kind"] = "Friend-Requested" }),
		"empty handle":     edit(t, func(e map[string]any) { summary(e)["actor_handle"] = "" }),
		"bad actor":        edit(t, func(e map[string]any) { summary(e)["actor_id"] = "nope" }),
		"bad event id":     edit(t, func(e map[string]any) { e["id"] = "1" }),
		"string version":   edit(t, func(e map[string]any) { e["version"] = "1" }),
		"no data":          edit(t, func(e map[string]any) { delete(e, "data") }),
		"no occurred_at":   edit(t, func(e map[string]any) { delete(e, "occurred_at") }),
		"braced uuid":      edit(t, func(e map[string]any) { data(e)["notification_id"] = "{5b3e1c0a-1f6d-4e7a-8c2b-9d0e1f2a3b4c}" }),
		"no notification":  edit(t, func(e map[string]any) { delete(data(e), "notification_id") }),
		"summary is array": edit(t, func(e map[string]any) { data(e)["summary"] = []any{} }),
	}
	for name, body := range cases {
		t.Run(name, func(t *testing.T) {
			inst, jerr := jsonschema.UnmarshalJSON(strings.NewReader(body))
			schemaOK := jerr == nil && s.Validate(inst) == nil
			_, _, err := Parse([]byte(body))
			if (err == nil) != schemaOK {
				t.Errorf("Parse error = %v, schema valid = %v", err, schemaOK)
			}
		})
	}
}

func TestParseBuildsTheNotificationMessage(t *testing.T) {
	userID, msg, err := Parse([]byte(validEvent))
	if err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(msg)
	want := `{"type":"notification","id":"5b3e1c0a-1f6d-4e7a-8c2b-9d0e1f2a3b4c","data":{"kind":"friend_requested","created_at":"2026-12-12T16:00:00Z","summary":{"actor_id":"11111111-2222-4333-8444-555555555555","actor_handle":"arun"}}}`
	if userID != "0f1e2d3c-4b5a-4968-8776-655443322110" || string(b) != want {
		t.Errorf("user %s, message %s", userID, b)
	}
}

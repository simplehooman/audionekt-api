// Package eventschema validates events against packages/contracts/events, for tests.
package eventschema

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"testing"

	"github.com/santhosh-tekuri/jsonschema/v6"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/testdb"
)

const baseURL = "https://audionekt.com/contracts/events/"

var (
	once     sync.Once
	compiler *jsonschema.Compiler
	loadErr  error
)

func load() {
	root, err := testdb.RepoRoot()
	if err != nil {
		loadErr = err
		return
	}
	files, err := filepath.Glob(filepath.Join(root, "packages", "contracts", "events", "*.json"))
	if err == nil && len(files) == 0 {
		err = errors.New("no event schemas in packages/contracts/events")
	}
	if err != nil {
		loadErr = err
		return
	}
	c := jsonschema.NewCompiler()
	c.AssertFormat()
	for _, f := range files {
		raw, err := os.ReadFile(f) //nolint:gosec // schema files under the repo root
		if err != nil {
			loadErr = err
			return
		}
		doc, err := jsonschema.UnmarshalJSON(bytes.NewReader(raw))
		if err != nil {
			loadErr = fmt.Errorf("%s: %w", f, err)
			return
		}
		if err := c.AddResource(baseURL+filepath.Base(f), doc); err != nil {
			loadErr = err
			return
		}
	}
	compiler = c
}

// Validate fails t unless payload is an envelope matching the schema for its type and version.
func Validate(t testing.TB, payload []byte) {
	t.Helper()
	once.Do(load)
	if loadErr != nil {
		t.Fatal(loadErr)
	}
	var head struct {
		Type    string `json:"type"`
		Version int    `json:"version"`
	}
	if err := json.Unmarshal(payload, &head); err != nil {
		t.Fatalf("event is not JSON: %v", err)
	}
	schema, err := compiler.Compile(fmt.Sprintf("%s%s.v%d.json", baseURL, head.Type, head.Version))
	if err != nil {
		t.Fatalf("no schema for %s v%d: %v", head.Type, head.Version, err)
	}
	inst, err := jsonschema.UnmarshalJSON(bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	if err := schema.Validate(inst); err != nil {
		t.Fatalf("%s does not match its schema: %v\n%s", head.Type, err, payload)
	}
}

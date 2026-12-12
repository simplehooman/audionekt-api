package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

func TestUsageErrors(t *testing.T) {
	for _, args := range [][]string{{}, {"bogus"}, {"sync"}, {"sync", "nope"}, {"sync", "a", "b"}, {"seed", "x"}} {
		var u usageError
		if err := run(context.Background(), args, &bytes.Buffer{}); !errors.As(err, &u) {
			t.Errorf("%q: err = %v, want a usage error", args, err)
		}
	}
}

func TestSourcesListsNoop(t *testing.T) {
	var out bytes.Buffer
	if err := run(context.Background(), []string{"sources"}, &out); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out.String(), "noop") {
		t.Errorf("out = %q", out.String())
	}
}

func TestServeRejectsUnknownSource(t *testing.T) {
	t.Setenv("INGEST_SOURCES", "noop,nope")
	var u usageError
	if err := run(context.Background(), []string{"serve"}, &bytes.Buffer{}); !errors.As(err, &u) {
		t.Errorf("err = %v", err)
	}
}

func TestLoggerWritesJSON(t *testing.T) {
	var out bytes.Buffer
	newLogger("debug", &out).Debug("hello", "k", 1)
	var line map[string]any
	if err := json.Unmarshal(out.Bytes(), &line); err != nil {
		t.Fatalf("not JSON: %q", out.String())
	}
	if line["msg"] != "hello" || line["service"] != "ingestion" || line["level"] != "DEBUG" {
		t.Errorf("line = %v", line)
	}
}

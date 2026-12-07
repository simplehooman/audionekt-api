package config

import (
	"testing"
	"time"
)

func env(m map[string]string) func(string) string {
	return func(k string) string { return m[k] }
}

func TestParseDefaults(t *testing.T) {
	c, err := parse(env(map[string]string{"DB_PASSWORD": "pw"}))
	if err != nil {
		t.Fatal(err)
	}
	if c.DatabaseURL != "postgres://audionekt:pw@localhost:5432/audionekt" {
		t.Errorf("DatabaseURL = %q", c.DatabaseURL)
	}
	if c.HTTPAddr != ":8090" || c.Interval != 24*time.Hour || c.LogLevel != "info" || len(c.Sources) != 0 {
		t.Errorf("unexpected defaults: %+v", c)
	}
}

func TestParseOverrides(t *testing.T) {
	c, err := parse(env(map[string]string{
		"DB_HOST": "postgres", "DB_PORT": "5433", "DB_NAME": "db", "DB_USER": "u", "DB_PASSWORD": "p@ss",
		"DB_SSLMODE": "disable", "INGEST_HTTP_PORT": "9000", "INGEST_SOURCES": " noop, osm ,,",
		"INGEST_INTERVAL": "6h", "INGEST_LOG_LEVEL": "debug",
	}))
	if err != nil {
		t.Fatal(err)
	}
	if c.DatabaseURL != "postgres://u:p%40ss@postgres:5433/db?sslmode=disable" {
		t.Errorf("DatabaseURL = %q", c.DatabaseURL)
	}
	if c.HTTPAddr != ":9000" || c.Interval != 6*time.Hour || c.LogLevel != "debug" {
		t.Errorf("unexpected config: %+v", c)
	}
	if len(c.Sources) != 2 || c.Sources[0] != "noop" || c.Sources[1] != "osm" {
		t.Errorf("Sources = %q", c.Sources)
	}
}

func TestParseRejectsBadValues(t *testing.T) {
	for name, m := range map[string]map[string]string{
		"interval": {"INGEST_INTERVAL": "soon"},
		"negative": {"INGEST_INTERVAL": "-1h"},
		"port":     {"DB_PORT": "x"},
	} {
		if _, err := parse(env(m)); err == nil {
			t.Errorf("%s: expected an error", name)
		}
	}
}

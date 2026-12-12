package config

import (
	"strings"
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
	if c.HTTPAddr != ":8090" || c.Mode != "fixtures" || c.LogLevel != "info" || len(c.Sources) != 0 {
		t.Errorf("unexpected defaults: %+v", c)
	}
	if c.Interval("ticketmaster") != 6*time.Hour || c.Interval("osm") != 168*time.Hour ||
		c.Interval("overture") != 168*time.Hour || c.Interval("neighborhoods") != 720*time.Hour || c.Interval("noop") != 24*time.Hour {
		t.Errorf("unexpected defaults: %+v", c)
	}
}

func TestParseOverrides(t *testing.T) {
	c, err := parse(env(map[string]string{
		"DB_HOST": "postgres", "DB_PORT": "5433", "DB_NAME": "db", "DB_USER": "u", "DB_PASSWORD": "p@ss",
		"DB_SSLMODE": "disable", "INGEST_HTTP_PORT": "9000", "INGEST_SOURCES": " noop, osm ,,",
		"INGEST_INTERVAL_NOOP": "6h", "INGEST_INTERVAL_OSM": "1h", "INGEST_LOG_LEVEL": "debug",
	}))
	if err != nil {
		t.Fatal(err)
	}
	if c.DatabaseURL != "postgres://u:p%40ss@postgres:5433/db?sslmode=disable" {
		t.Errorf("DatabaseURL = %q", c.DatabaseURL)
	}
	if c.HTTPAddr != ":9000" || c.Interval("noop") != 6*time.Hour || c.Interval("osm") != time.Hour || c.LogLevel != "debug" {
		t.Errorf("unexpected config: %+v", c)
	}
	if len(c.Sources) != 2 || c.Sources[0] != "noop" || c.Sources[1] != "osm" {
		t.Errorf("Sources = %q", c.Sources)
	}
}

func TestParseRejectsBadValues(t *testing.T) {
	for name, m := range map[string]map[string]string{
		"interval": {"INGEST_INTERVAL_OSM": "soon"},
		"negative": {"INGEST_INTERVAL_TICKETMASTER": "-1h"},
		"mode":     {"INGEST_MODE": "replay"},
		"mq port":  {"RABBITMQ_PORT": "x"},
		"relay":    {"INGEST_OUTBOX_RELAY_INTERVAL": "0s"},
		"retain":   {"INGEST_OUTBOX_RETENTION": "a week"},
		"port":     {"DB_PORT": "x"},
	} {
		if _, err := parse(env(m)); err == nil {
			t.Errorf("%s: expected an error", name)
		}
	}
}

func TestParseLiveModeSchedulesLiveSources(t *testing.T) {
	c, err := parse(env(map[string]string{"INGEST_MODE": "live"}))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Join(c.Sources, ",") != "neighborhoods,ticketmaster,osm,overture" {
		t.Errorf("Sources = %q", c.Sources)
	}
	c, err = parse(env(map[string]string{"INGEST_MODE": "live", "INGEST_SOURCES": "ticketmaster"}))
	if err != nil || strings.Join(c.Sources, ",") != "ticketmaster" {
		t.Errorf("Sources = %q, %v", c.Sources, err)
	}
}

func TestParseOutbox(t *testing.T) {
	c, err := parse(env(map[string]string{}))
	if err != nil {
		t.Fatal(err)
	}
	if c.AMQPURL != "amqp://audionekt:@localhost:5672" || c.RelayInterval != 5*time.Second || c.OutboxRetention != 7*24*time.Hour {
		t.Errorf("defaults: %q %v %v", c.AMQPURL, c.RelayInterval, c.OutboxRetention)
	}
	c, err = parse(env(map[string]string{
		"RABBITMQ_HOST": "rabbitmq", "RABBITMQ_PORT": "5673", "RABBITMQ_USERNAME": "u", "RABBITMQ_PASSWORD": "p/w",
		"INGEST_OUTBOX_RELAY_INTERVAL": "1s", "INGEST_OUTBOX_RETENTION": "48h",
	}))
	if err != nil {
		t.Fatal(err)
	}
	if c.AMQPURL != "amqp://u:p%2Fw@rabbitmq:5673" || c.RelayInterval != time.Second || c.OutboxRetention != 48*time.Hour {
		t.Errorf("overrides: %q %v %v", c.AMQPURL, c.RelayInterval, c.OutboxRetention)
	}
}

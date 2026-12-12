// Package config reads the ingestion service configuration from the environment.
package config

import (
	"fmt"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config holds runtime settings for the ingestion CLI and scheduler.
type Config struct {
	// DatabaseURL is the Postgres connection string.
	DatabaseURL string
	// HTTPAddr is where `serve` listens for /healthz.
	HTTPAddr string
	// Mode is "fixtures" (read committed fixtures) or "live" (call real sources).
	Mode string
	// Sources are the sources `serve` schedules; empty means none.
	Sources []string
	// Intervals between scheduled runs, by source name.
	Intervals map[string]time.Duration
	// LogLevel is the slog severity threshold (for example, "info" or "debug").
	LogLevel string
	// AMQPURL is the RabbitMQ URL the outbox relay publishes events to.
	AMQPURL string
	// RelayInterval is how often `serve` relays unpublished outbox events.
	RelayInterval time.Duration
	// OutboxRetention is how long published outbox rows are kept before cleanup deletes them.
	OutboxRetention time.Duration
}

// LiveSources are the sources `serve` schedules in live mode, and the order the seed
// runs them in.
var LiveSources = []string{"neighborhoods", "ticketmaster", "osm", "overture"}

// DefaultIntervals are the live schedules; INGEST_INTERVAL_<SOURCE> overrides them.
var DefaultIntervals = map[string]time.Duration{
	"neighborhoods": 30 * 24 * time.Hour,
	"ticketmaster":  6 * time.Hour,
	"osm":           7 * 24 * time.Hour,
	"overture":      7 * 24 * time.Hour,
}

// Interval is the schedule for source name (24h for sources without a default).
func (c Config) Interval(name string) time.Duration {
	if d, ok := c.Intervals[name]; ok {
		return d
	}
	return 24 * time.Hour
}

// FromEnv builds the config from DB_*, RABBITMQ_* and INGEST_* variables (see .env.example).
func FromEnv() (Config, error) {
	return parse(os.Getenv)
}

func parse(getenv func(string) string) (Config, error) {
	get := func(key, def string) string {
		if v := strings.TrimSpace(getenv(key)); v != "" {
			return v
		}
		return def
	}

	mode := get("INGEST_MODE", "fixtures")
	if mode != "fixtures" && mode != "live" {
		return Config{}, fmt.Errorf("INGEST_MODE: want fixtures or live, got %q", mode)
	}

	port, err := strconv.Atoi(get("DB_PORT", "5432"))
	if err != nil {
		return Config{}, fmt.Errorf("DB_PORT: %w", err)
	}
	dsn := url.URL{
		Scheme: "postgres",
		User:   url.UserPassword(get("DB_USER", "audionekt"), get("DB_PASSWORD", "")),
		Host:   fmt.Sprintf("%s:%d", get("DB_HOST", "localhost"), port),
		Path:   "/" + get("DB_NAME", "audionekt"),
	}
	if sslmode := get("DB_SSLMODE", ""); sslmode != "" {
		dsn.RawQuery = url.Values{"sslmode": {sslmode}}.Encode()
	}

	mqPort, err := strconv.Atoi(get("RABBITMQ_PORT", "5672"))
	if err != nil {
		return Config{}, fmt.Errorf("RABBITMQ_PORT: %w", err)
	}
	amqpURL := url.URL{
		Scheme: "amqp",
		User:   url.UserPassword(get("RABBITMQ_USERNAME", "audionekt"), get("RABBITMQ_PASSWORD", "")),
		Host:   fmt.Sprintf("%s:%d", get("RABBITMQ_HOST", "localhost"), mqPort),
	}
	duration := func(key string, def time.Duration) (time.Duration, error) {
		v := get(key, "")
		if v == "" {
			return def, nil
		}
		d, err := time.ParseDuration(v)
		if err != nil || d <= 0 {
			return 0, fmt.Errorf("%s: want a positive duration like 5s, got %q", key, v)
		}
		return d, nil
	}
	relayInterval, err := duration("INGEST_OUTBOX_RELAY_INTERVAL", 5*time.Second)
	if err != nil {
		return Config{}, err
	}
	retention, err := duration("INGEST_OUTBOX_RETENTION", 7*24*time.Hour)
	if err != nil {
		return Config{}, err
	}

	defSources := ""
	if mode == "live" {
		defSources = strings.Join(LiveSources, ",")
	}
	var sources []string
	intervals := map[string]time.Duration{}
	for name, d := range DefaultIntervals {
		intervals[name] = d
	}
	for s := range strings.SplitSeq(get("INGEST_SOURCES", defSources), ",") {
		if s = strings.TrimSpace(s); s != "" {
			sources = append(sources, s)
		}
	}
	for _, name := range append(append([]string{}, LiveSources...), sources...) {
		key := "INGEST_INTERVAL_" + strings.ToUpper(name)
		v := getenv(key)
		if strings.TrimSpace(v) == "" {
			continue
		}
		d, err := time.ParseDuration(strings.TrimSpace(v))
		if err != nil || d <= 0 {
			return Config{}, fmt.Errorf("%s: want a positive duration like 6h, got %q", key, v)
		}
		intervals[name] = d
	}

	return Config{
		DatabaseURL: dsn.String(),
		HTTPAddr:    ":" + get("INGEST_HTTP_PORT", "8090"),
		Mode:        mode,
		Sources:     sources,
		Intervals:   intervals,
		LogLevel:    get("INGEST_LOG_LEVEL", "info"),

		AMQPURL:         amqpURL.String(),
		RelayInterval:   relayInterval,
		OutboxRetention: retention,
	}, nil
}

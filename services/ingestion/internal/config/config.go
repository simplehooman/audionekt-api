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

type Config struct {
	DatabaseURL string
	// HTTPAddr is where `serve` listens for /healthz.
	HTTPAddr string
	// Sources are the sources `serve` schedules; empty means none.
	Sources []string
	// Interval between scheduled runs of each source in `serve`.
	Interval time.Duration
	LogLevel string
}

// FromEnv builds the config from DB_* and INGEST_* variables (see .env.example).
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

	interval, err := time.ParseDuration(get("INGEST_INTERVAL", "24h"))
	if err != nil || interval <= 0 {
		return Config{}, fmt.Errorf("INGEST_INTERVAL: want a positive duration like 6h, got %q", getenv("INGEST_INTERVAL"))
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

	var sources []string
	for s := range strings.SplitSeq(get("INGEST_SOURCES", ""), ",") {
		if s = strings.TrimSpace(s); s != "" {
			sources = append(sources, s)
		}
	}

	return Config{
		DatabaseURL: dsn.String(),
		HTTPAddr:    ":" + get("INGEST_HTTP_PORT", "8090"),
		Sources:     sources,
		Interval:    interval,
		LogLevel:    get("INGEST_LOG_LEVEL", "info"),
	}, nil
}

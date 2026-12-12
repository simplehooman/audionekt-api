// Package config reads the realtime service's settings from environment variables.
package config

import (
	"errors"
	"fmt"
	"log/slog"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config is the realtime service's runtime configuration.
type Config struct {
	// HTTPAddr is the listen address for /ws, /healthz and /readyz (for example ":8095").
	HTTPAddr string
	// CoreAPIURL is the core API base URL; sessions are validated with its GET /me.
	CoreAPIURL string
	// SessionCookie is the name of the core API's session cookie forwarded to GET /me.
	SessionCookie string
	// AllowedOrigins are the exact browser origins allowed to open /ws.
	AllowedOrigins []string
	// RedisAddr is Redis's host:port.
	RedisAddr string
	// RedisPassword authenticates to Redis; empty for none.
	RedisPassword string
	// PingInterval is how often the server pings each connection.
	PingInterval time.Duration
	// PongTimeout is how long a connection has to answer a ping before it is closed.
	PongTimeout time.Duration
	// WriteTimeout bounds each write to a connection.
	WriteTimeout time.Duration
	// SendBuffer is how many messages may queue per connection before it counts as slow.
	SendBuffer int
	// MaxMessageBytes is the largest message a client may send.
	MaxMessageBytes int64
	// PresenceTTL is how long a connection stays in Redis presence without a heartbeat.
	PresenceTTL time.Duration
	// ShutdownTimeout bounds graceful shutdown.
	ShutdownTimeout time.Duration
	// LogLevel is the minimum slog level: debug, info, warn or error.
	LogLevel slog.Level
	// AMQPURL is the RabbitMQ URL notification.created events are consumed from.
	AMQPURL string
	// Prefetch is how many unacked notification events an instance holds at once.
	Prefetch int
}

// FromEnv reads Config from the environment, applying defaults for unset variables.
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
	var errs []error
	duration := func(key, def string) time.Duration {
		d, err := time.ParseDuration(get(key, def))
		if err != nil || d <= 0 {
			errs = append(errs, fmt.Errorf("%s: want a positive duration like 30s", key))
		}
		return d
	}
	positive := func(key, def string) int64 {
		n, err := strconv.ParseInt(get(key, def), 10, 64)
		if err != nil || n <= 0 {
			errs = append(errs, fmt.Errorf("%s: want a positive integer", key))
		}
		return n
	}

	cfg := Config{
		HTTPAddr:        ":" + get("REALTIME_HTTP_PORT", "8095"),
		CoreAPIURL:      strings.TrimRight(get("CORE_API_URL", "http://localhost:8080"), "/"),
		SessionCookie:   get("REALTIME_SESSION_COOKIE", "AUDIONEKT_SESSION"),
		RedisAddr:       get("REDIS_ADDR", "localhost:6379"),
		RedisPassword:   getenv("REDIS_PASSWORD"),
		PingInterval:    duration("REALTIME_PING_INTERVAL", "25s"),
		PongTimeout:     duration("REALTIME_PONG_TIMEOUT", "10s"),
		WriteTimeout:    duration("REALTIME_WRITE_TIMEOUT", "10s"),
		SendBuffer:      int(positive("REALTIME_SEND_BUFFER", "32")),
		MaxMessageBytes: positive("REALTIME_MAX_MESSAGE_BYTES", "4096"),
		PresenceTTL:     duration("REALTIME_PRESENCE_TTL", "90s"),
		ShutdownTimeout: duration("REALTIME_SHUTDOWN_TIMEOUT", "10s"),
		Prefetch:        int(positive("REALTIME_PREFETCH", "32")),
	}
	amqpURL := url.URL{
		Scheme: "amqp",
		User:   url.UserPassword(get("RABBITMQ_USERNAME", "audionekt"), getenv("RABBITMQ_PASSWORD")),
		Host:   fmt.Sprintf("%s:%d", get("RABBITMQ_HOST", "localhost"), positive("RABBITMQ_PORT", "5672")),
	}
	cfg.AMQPURL = amqpURL.String()
	if err := cfg.LogLevel.UnmarshalText([]byte(get("REALTIME_LOG_LEVEL", "info"))); err != nil {
		errs = append(errs, errors.New("REALTIME_LOG_LEVEL: want debug, info, warn or error"))
	}
	if u, err := url.Parse(cfg.CoreAPIURL); err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		errs = append(errs, errors.New("CORE_API_URL: want an http(s) URL"))
	}
	for o := range strings.SplitSeq(getenv("REALTIME_ALLOWED_ORIGINS"), ",") {
		if o = strings.TrimSpace(o); o != "" {
			cfg.AllowedOrigins = append(cfg.AllowedOrigins, strings.TrimRight(o, "/"))
		}
	}
	if len(cfg.AllowedOrigins) == 0 {
		errs = append(errs, errors.New("REALTIME_ALLOWED_ORIGINS: set at least one browser origin"))
	}
	if cfg.PongTimeout >= cfg.PingInterval {
		errs = append(errs, errors.New("REALTIME_PONG_TIMEOUT must be shorter than REALTIME_PING_INTERVAL"))
	}
	if cfg.PresenceTTL <= cfg.PingInterval+cfg.PongTimeout {
		errs = append(errs, errors.New("REALTIME_PRESENCE_TTL must exceed REALTIME_PING_INTERVAL + REALTIME_PONG_TIMEOUT"))
	}
	return cfg, errors.Join(errs...)
}

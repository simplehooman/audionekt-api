package config

import (
	"strings"
	"testing"
	"time"
)

func env(m map[string]string) func(string) string {
	return func(k string) string { return m[k] }
}

func TestDefaults(t *testing.T) {
	cfg, err := parse(env(map[string]string{"REALTIME_ALLOWED_ORIGINS": "http://localhost:3000/, https://a.example"}))
	if err != nil {
		t.Fatal(err)
	}
	if cfg.HTTPAddr != ":8095" || cfg.SessionCookie != "AUDIONEKT_SESSION" || cfg.SendBuffer != 32 ||
		cfg.PingInterval != 25*time.Second || cfg.MaxMessageBytes != 4096 {
		t.Fatalf("unexpected defaults: %+v", cfg)
	}
	if got := strings.Join(cfg.AllowedOrigins, " "); got != "http://localhost:3000 https://a.example" {
		t.Fatalf("origins = %q", got)
	}
	if cfg.AMQPURL != "amqp://audionekt:@localhost:5672" || cfg.Prefetch != 32 {
		t.Fatalf("amqp %q, prefetch %d", cfg.AMQPURL, cfg.Prefetch)
	}
}

func TestRabbitMQ(t *testing.T) {
	cfg, err := parse(env(map[string]string{
		"REALTIME_ALLOWED_ORIGINS": "http://localhost:3000",
		"RABBITMQ_HOST":            "rabbitmq",
		"RABBITMQ_PORT":            "5673",
		"RABBITMQ_USERNAME":        "rt",
		"RABBITMQ_PASSWORD":        "p@ss/word",
		"REALTIME_PREFETCH":        "4",
	}))
	if err != nil {
		t.Fatal(err)
	}
	if cfg.AMQPURL != "amqp://rt:p%40ss%2Fword@rabbitmq:5673" || cfg.Prefetch != 4 {
		t.Fatalf("amqp %q, prefetch %d", cfg.AMQPURL, cfg.Prefetch)
	}
	if _, err := parse(env(map[string]string{"REALTIME_ALLOWED_ORIGINS": "http://localhost:3000", "REALTIME_PREFETCH": "0"})); err == nil ||
		!strings.Contains(err.Error(), "REALTIME_PREFETCH") {
		t.Fatalf("prefetch 0: %v", err)
	}
}

func TestInvalid(t *testing.T) {
	_, err := parse(env(map[string]string{
		"CORE_API_URL":           "ftp://x",
		"REALTIME_PING_INTERVAL": "5s",
		"REALTIME_PONG_TIMEOUT":  "10s",
		"REALTIME_SEND_BUFFER":   "0",
		"REALTIME_LOG_LEVEL":     "loud",
		"REALTIME_PRESENCE_TTL":  "nope",
	}))
	if err == nil {
		t.Fatal("want error")
	}
	for _, want := range []string{"CORE_API_URL", "REALTIME_ALLOWED_ORIGINS", "REALTIME_PONG_TIMEOUT", "REALTIME_SEND_BUFFER", "REALTIME_LOG_LEVEL", "REALTIME_PRESENCE_TTL"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("error %q does not mention %s", err, want)
		}
	}
}

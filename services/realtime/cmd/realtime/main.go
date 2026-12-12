// Command realtime holds authenticated WebSocket connections, tracks presence in Redis and
// pushes notifications from RabbitMQ to connected users.
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/redis/go-redis/v9"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/auth"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/config"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/delivery"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/hub"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/presence"
	"github.com/simplehooman/audionekt-api/services/realtime/internal/server"
)

const usage = `usage: realtime <command>

commands:
  serve        serve /ws, /healthz and /readyz
  healthcheck  exit 0 if the local /healthz is UP (for container healthchecks)
`

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	err := run(ctx, os.Args[1:], os.Stdout)
	stop()
	if err != nil {
		var u usageError
		if errors.As(err, &u) {
			fmt.Fprint(os.Stderr, string(u)+"\n"+usage)
			os.Exit(2)
		}
		os.Exit(1)
	}
}

// usageError reports a CLI invocation or configuration error that prints command usage.
type usageError string

func (u usageError) Error() string { return string(u) }

func run(ctx context.Context, args []string, stdout io.Writer) error {
	if len(args) == 0 {
		return usageError("missing command")
	}
	cfg, err := config.FromEnv()
	if err != nil {
		return usageError(err.Error())
	}
	log := slog.New(slog.NewJSONHandler(stdout, &slog.HandlerOptions{Level: cfg.LogLevel})).With("service", "realtime")

	switch cmd := args[0]; cmd {
	case "healthcheck":
		return healthcheck(ctx, cfg.HTTPAddr)
	case "serve":
		rdb := redis.NewClient(&redis.Options{Addr: cfg.RedisAddr, Password: cfg.RedisPassword})
		defer func() { _ = rdb.Close() }()
		pres := presence.New(rdb, cfg.PresenceTTL)
		h := hub.New()
		sub := delivery.NewSubscriber(rdb, h, log)
		h.SetWatcher(sub)
		consumer := &delivery.Consumer{URL: cfg.AMQPURL, Prefetch: cfg.Prefetch, Redis: rdb, Log: log}
		var wg sync.WaitGroup
		defer wg.Wait()
		wg.Go(func() { sub.Run(ctx) })
		wg.Go(func() { consumer.Run(ctx) })
		s := &server.Server{
			Config:   cfg,
			Auth:     auth.New(cfg.CoreAPIURL, cfg.SessionCookie, nil),
			Presence: pres,
			Redis:    pres,
			Hub:      h,
			Log:      log,
		}
		if err := s.Run(ctx); err != nil {
			log.Error("serve failed", "error", err)
			return err
		}
		return nil
	default:
		return usageError("unknown command " + cmd)
	}
}

func healthcheck(ctx context.Context, addr string) error {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://127.0.0.1"+addr[strings.LastIndex(addr, ":"):]+"/healthz", nil)
	if err != nil {
		return err
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		return err
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		fmt.Fprintln(os.Stderr, "healthz:", resp.Status)
		return errors.New(resp.Status)
	}
	return nil
}

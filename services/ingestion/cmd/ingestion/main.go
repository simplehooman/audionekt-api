// Command ingestion syncs map data (venues, shows, places) into the core API's
// Postgres. See services/ingestion/README.md.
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
	"syscall"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/config"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/outbox"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/runlog"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/server"
	"github.com/simplehooman/audionekt-api/services/ingestion/internal/source"
)

const usage = `usage: ingestion <command>

commands:
  serve            serve /healthz, seed an empty database, run INGEST_SOURCES on schedule,
                   relay outbox events to RabbitMQ
  sync <source>    run one sync of <source>, relay its outbox events, then exit
  sources          list the registered sources
  healthcheck      exit 0 if the local /healthz is UP (for container healthchecks)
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
	log := newLogger(cfg.LogLevel, stdout)

	switch cmd := args[0]; cmd {
	case "sources":
		_, err := fmt.Fprintln(stdout, strings.Join(source.Names(), "\n"))
		return err
	case "healthcheck":
		return healthcheck(ctx, cfg.HTTPAddr)
	case "sync":
		if len(args) != 2 {
			return usageError("sync takes exactly one source")
		}
		src, err := source.Lookup(args[1])
		if err != nil {
			return usageError(err.Error())
		}
		return withDB(ctx, cfg, log, func(deps source.Deps) error {
			_, err := runlog.Run(ctx, deps, src)
			relayOnce(ctx, cfg, deps)
			return err
		})
	case "serve":
		srcs := make([]source.Source, 0, len(cfg.Sources))
		for _, name := range cfg.Sources {
			src, err := source.Lookup(name)
			if err != nil {
				return usageError("INGEST_SOURCES: " + err.Error())
			}
			srcs = append(srcs, src)
		}
		seed := make([]source.Source, 0, len(config.LiveSources))
		for _, name := range config.LiveSources {
			src, err := source.Lookup(name)
			if err != nil {
				return err
			}
			seed = append(seed, src)
		}
		log.Info("ingestion mode", "mode", cfg.Mode)
		return withDB(ctx, cfg, log, func(deps source.Deps) error {
			publisher := &outbox.AMQP{URL: cfg.AMQPURL}
			defer publisher.Close()
			s := &server.Server{
				Addr: cfg.HTTPAddr, Deps: deps, Sources: srcs, Interval: cfg.Interval, Seed: seed,
				Relay: newRelay(cfg, deps, publisher), RelayInterval: cfg.RelayInterval,
			}
			if err := s.Run(ctx); err != nil {
				log.Error("serve failed", "error", err)
				return err
			}
			return nil
		})
	default:
		return usageError("unknown command " + cmd)
	}
}

func withDB(ctx context.Context, cfg config.Config, log *slog.Logger, fn func(source.Deps) error) error {
	pool, err := pgxpool.New(ctx, cfg.DatabaseURL)
	if err != nil {
		log.Error("database config", "error", err)
		return err
	}
	defer pool.Close()
	return fn(source.Deps{DB: pool, Log: log})
}

func newRelay(cfg config.Config, deps source.Deps, publisher outbox.Publisher) *outbox.Relay {
	return &outbox.Relay{DB: deps.DB, Publisher: publisher, Log: deps.Log, Retention: cfg.OutboxRetention}
}

// relayOnce publishes what a sync wrote to the outbox. A broker failure doesn't fail the
// sync: the events stay in the outbox and serve's relay publishes them.
func relayOnce(ctx context.Context, cfg config.Config, deps source.Deps) {
	publisher := &outbox.AMQP{URL: cfg.AMQPURL}
	defer publisher.Close()
	n, err := newRelay(cfg, deps, publisher).Flush(ctx)
	if err != nil {
		deps.Log.Warn("outbox relay failed; unpublished events stay for serve to relay", "published", n, "error", err)
		return
	}
	deps.Log.Info("outbox events published", "events", n)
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

func newLogger(level string, w io.Writer) *slog.Logger {
	var l slog.Level
	if err := l.UnmarshalText([]byte(level)); err != nil {
		l = slog.LevelInfo
	}
	return slog.New(slog.NewJSONHandler(w, &slog.HandlerOptions{Level: l})).With("service", "ingestion")
}

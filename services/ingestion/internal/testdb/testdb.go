// Package testdb starts Postgres for tests: the image is built from infra/postgres and
// the schema comes from running the flyway/flyway image (at core-api's pinned version)
// against services/core-api's migration folder. Go never copies the schema.
package testdb

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/moby/moby/api/types/container"
	"github.com/testcontainers/testcontainers-go"
	"github.com/testcontainers/testcontainers-go/network"
	"github.com/testcontainers/testcontainers-go/wait"
)

const (
	user     = "test"
	password = "test"
	dbName   = "test"
	alias    = "postgres"
)

// DB wraps a disposable Testcontainers Postgres instance migrated with Flyway.
type DB struct {
	// Pool is the pgx connection pool connected to the test database.
	Pool *pgxpool.Pool
	// URL is a postgres:// connection string reachable from the test process.
	URL string
	// terminate stops and removes the test database container and network.
	terminate func()
}

// Main is for TestMain: it starts the database, runs the tests and cleans up.
//
//	var db *testdb.DB
//	func TestMain(m *testing.M) { testdb.Main(m, &db) }
func Main(m *testing.M, db **DB) {
	d, err := Start(context.Background())
	if err != nil {
		fmt.Fprintln(os.Stderr, "testdb:", err)
		os.Exit(1)
	}
	*db = d
	code := m.Run()
	d.Close()
	os.Exit(code)
}

func Start(ctx context.Context) (_ *DB, err error) {
	root, err := repoRoot()
	if err != nil {
		return nil, err
	}
	flywayVersion, err := FlywayVersion(root)
	if err != nil {
		return nil, err
	}

	var cleanups []func()
	cleanup := func() {
		for i := len(cleanups) - 1; i >= 0; i-- {
			cleanups[i]()
		}
	}
	defer func() {
		if err != nil {
			cleanup()
		}
	}()

	net, err := network.New(ctx)
	if err != nil {
		return nil, fmt.Errorf("network: %w", err)
	}
	cleanups = append(cleanups, func() { _ = net.Remove(context.Background()) })

	pg, err := testcontainers.Run(ctx, "",
		testcontainers.WithDockerfile(testcontainers.FromDockerfile{
			Context: filepath.Join(root, "infra", "postgres"),
			Repo:    "audionekt-test/postgres-postgis",
			// go test runs packages in parallel; one tag per process so concurrent
			// builds don't replace each other's image. The layer cache keeps it fast.
			Tag: fmt.Sprintf("test-%d", os.Getpid()),
		}),
		testcontainers.WithEnv(map[string]string{
			"POSTGRES_USER": user, "POSTGRES_PASSWORD": password, "POSTGRES_DB": dbName,
		}),
		testcontainers.WithExposedPorts("5432/tcp"),
		network.WithNetwork([]string{alias}, net),
		testcontainers.WithWaitStrategy(
			wait.ForLog("database system is ready to accept connections").WithOccurrence(2).WithStartupTimeout(2*time.Minute),
			wait.ForListeningPort("5432/tcp"),
		),
	)
	if pg != nil {
		cleanups = append(cleanups, func() { _ = pg.Terminate(context.Background()) })
	}
	if err != nil {
		return nil, fmt.Errorf("postgres: %w", err)
	}

	if err := migrate(ctx, root, flywayVersion, net.Name); err != nil {
		return nil, err
	}

	host, err := pg.Host(ctx)
	if err != nil {
		return nil, err
	}
	port, err := pg.MappedPort(ctx, "5432/tcp")
	if err != nil {
		return nil, err
	}
	url := fmt.Sprintf("postgres://%s:%s@%s:%s/%s?sslmode=disable", user, password, host, port.Port(), dbName)
	pool, err := pgxpool.New(ctx, url)
	if err != nil {
		return nil, err
	}
	cleanups = append(cleanups, pool.Close)
	if err := pool.Ping(ctx); err != nil {
		return nil, err
	}
	return &DB{Pool: pool, URL: url, terminate: cleanup}, nil
}

func (d *DB) Close() { d.terminate() }

// Truncate empties the given tables; use it between tests.
func (d *DB) Truncate(t testing.TB, tables ...string) {
	t.Helper()
	for _, table := range tables {
		if _, err := d.Pool.Exec(context.Background(), "TRUNCATE "+table+" CASCADE"); err != nil {
			t.Fatalf("truncate %s: %v", table, err)
		}
	}
}

func migrate(ctx context.Context, root, version, networkName string) error {
	migrations := filepath.Join(root, "services", "core-api", "src", "main", "resources", "db", "migration")
	fw, err := testcontainers.Run(ctx, "flyway/flyway:"+version,
		testcontainers.WithCmd(
			fmt.Sprintf("-url=jdbc:postgresql://%s:5432/%s", alias, dbName),
			"-user="+user, "-password="+password,
			"-locations=filesystem:/flyway/sql",
			// Placeholders core-api feeds from its environment (spring.flyway.placeholders).
			"-placeholders.tiles_db_password=tiles-reader-test",
			"-connectRetries=10",
			"migrate",
		),
		testcontainers.WithHostConfigModifier(func(hc *container.HostConfig) {
			hc.Binds = append(hc.Binds, migrations+":/flyway/sql:ro")
		}),
		network.WithNetworkName([]string{"flyway"}, networkName),
		testcontainers.WithWaitStrategy(wait.ForExit().WithExitTimeout(2*time.Minute)),
	)
	if fw != nil {
		defer func() { _ = fw.Terminate(context.Background()) }()
	}
	if err != nil {
		return fmt.Errorf("flyway: %w", err)
	}
	state, err := fw.State(ctx)
	if err != nil {
		return fmt.Errorf("flyway state: %w", err)
	}
	if state.ExitCode != 0 {
		logs := ""
		if r, lerr := fw.Logs(ctx); lerr == nil {
			b := make([]byte, 64<<10)
			n, _ := r.Read(b)
			logs = string(b[:n])
		}
		return fmt.Errorf("flyway migrate exited %d:\n%s", state.ExitCode, logs)
	}
	return nil
}

var flywayPin = regexp.MustCompile(`org\.flywaydb:flyway-core:([0-9][0-9.]*)`)

// FlywayVersion reads the Flyway version core-api pins in its build file, so the
// harness migrates with the same Flyway the app runs.
func FlywayVersion(root string) (string, error) {
	b, err := os.ReadFile(filepath.Join(root, "services", "core-api", "build.gradle.kts")) //nolint:gosec // fixed path under the repo root
	if err != nil {
		return "", err
	}
	m := flywayPin.FindSubmatch(b)
	if m == nil {
		return "", errors.New("no org.flywaydb:flyway-core:<version> pin in services/core-api/build.gradle.kts")
	}
	return string(m[1]), nil
}

// RepoRoot is the repository root (the directory holding go.work).
func RepoRoot() (string, error) { return repoRoot() }

// repoRoot walks up from the working directory to the directory holding go.work.
func repoRoot() (string, error) {
	dir, err := os.Getwd()
	if err != nil {
		return "", err
	}
	for {
		if _, err := os.Stat(filepath.Join(dir, "go.work")); err == nil {
			return dir, nil
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return "", errors.New("go.work not found above the working directory")
		}
		dir = parent
	}
}
